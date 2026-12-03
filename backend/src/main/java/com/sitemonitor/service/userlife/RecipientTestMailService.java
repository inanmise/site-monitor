package com.sitemonitor.service.userlife;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.RecipientTestStamp;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailTokens.Tone;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Bildirim grubu / takım adresi TEST POSTASI (Y2, 2026-12-03). Her adrese AYRI posta gider ki sonuç adres başına okunabilsin;
 * sonuç SINIFTIR (ham SMTP metni değil): {@code accepted} (sunucu kabul etti), {@code queued} (421 — yeniden denenecek),
 * {@code rejected} (sunucu reddetti / gönderilemedi), {@code inactive} (yalnız pasif hesaba ait adres — posta gitmez),
 * {@code disabled} (e-posta kanalı kapalı), {@code invalid} (adres biçimi geçersiz). Kişi başı dakikada
 * {@value #PER_MINUTE} test (küme geneli). Her adres bir {@code notification_logs} satırı; son sonuç
 * {@code recipient_test_stamps}'e hedefli yazılır.
 */
@Slf4j
@Service
public class RecipientTestMailService {

    public static final String TRIGGER_GROUP = "NOTIFICATION_GROUP_TEST";
    public static final String TRIGGER_TEAM = "TEAM_EMAIL_TEST";
    public static final int PER_MINUTE = 3;
    /** Tek testte en çok bu kadar adres (fazlası denenmez, {@code untested} sayılır). */
    public static final int MAX_ADDRESSES = 25;
    public static final List<String> CLASSES = List.of("accepted", "queued", "rejected", "inactive", "disabled", "invalid");

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>]{1,64}@[^\\s@,;<>]{1,190}\\.[^\\s@,;<>]{2,63}$");

    /** Kalıcı uç hatası: 429 sınır. */
    public static class LimitedException extends RuntimeException {
        public final long retryAfterSeconds;

        public LimitedException(long s) {
            super("rate");
            this.retryAfterSeconds = s;
        }
    }

    private final EmailNotificationService email;
    private final NotificationLogRepository logs;
    private final RateLimitCounterService counters;
    private final NamedParameterJdbcTemplate jdbc;
    private InactiveRecipientGuard inactiveGuard;
    private Clock clock = Clock.systemUTC();

    public RecipientTestMailService(EmailNotificationService email, NotificationLogRepository logs, RateLimitCounterService counters,
                                    JdbcTemplate jdbc) {
        this.email = email;
        this.logs = logs;
        this.counters = counters;
        this.jdbc = new NamedParameterJdbcTemplate(com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(jdbc, 10));
    }

    @Autowired(required = false)
    void setInactiveGuard(@Lazy InactiveRecipientGuard g) { this.inactiveGuard = g; }

    void setClock(Clock clock) { this.clock = clock; }

    /** Kişi başı dakikalık sınır — doluysa SAYMADAN {@link LimitedException}. */
    public void consume(String username) {
        String key = RateLimitCounterService.key("recipient-test", username == null ? "-" : username.toLowerCase(Locale.ROOT));
        long wait = counters.blockedSeconds(key);
        if (wait > 0) throw new LimitedException(wait);
        counters.hit(key, new RateLimitCounterService.Limit(60_000L, PER_MINUTE, 60_000L));
    }

    /**
     * Adres listesini dener. {@code kind} GROUP | TEAM, {@code label} = grup / takım adı (postada görünür), {@code actorName}
     * = deneyen kişi. Sonuç: {@code results[{address, result}]}, {@code counts{sınıf: n}}, {@code untested}, {@code ok}.
     */
    public Map<String, Object> test(String kind, long targetId, String label, String teamName, String rawEmails,
                                    String actorName) {
        List<String> all = parse(rawEmails);
        List<String> tried = all.size() > MAX_ADDRESSES ? all.subList(0, MAX_ADDRESSES) : all;
        boolean group = RecipientTestStamp.KIND_GROUP.equals(kind);
        String trigger = group ? TRIGGER_GROUP : TRIGGER_TEAM;
        String subject = "[Site Monitor] Test postası — " + (group ? "bildirim grubu " : "takım adresi ") + clip(label, 120);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String c : CLASSES) counts.put(c, 0);
        List<Map<String, Object>> results = new ArrayList<>();
        for (String addr : tried) {
            String cls;
            String status;
            if (!EMAIL.matcher(addr).matches()) {
                cls = "invalid";
                status = "SKIPPED: adres biçimi geçersiz";
            } else if (inactiveOnly(addr)) {
                cls = "inactive";
                status = "SKIPPED: pasif kullanıcı";
            } else {
                try {
                    MailDoc.Mail mail = build(group, label, teamName, actorName);
                    String st = email.sendHtml(new String[] {addr}, null, subject, mail.html(), mail.text(), null, false, null);
                    status = st == null ? "FAILED: yanıt yok" : st;
                } catch (RuntimeException e) {
                    status = "FAILED: " + e.getClass().getSimpleName();
                }
                cls = classOf(status);
            }
            counts.merge(cls, 1, Integer::sum);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("address", addr);
            r.put("result", cls);
            results.add(r);
            saveLog(label, addr, subject, trigger, status);
        }
        boolean ok = counts.get("rejected") == 0 && counts.get("invalid") == 0
                && counts.get("accepted") + counts.get("queued") > 0;
        String now = ISO.format(Instant.now(clock));
        String summary = summaryOf(counts);
        stamp(kind, targetId, now, ok ? now : null, clip(actorName, 120), summary);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("results", results);
        out.put("counts", counts);
        out.put("untested", all.size() - tried.size());
        out.put("addresses", all.size());
        out.put("ok", ok);
        out.put("tested_at", now);
        return out;
    }

    /** Test damgaları: {@code kind} × hedef kimlikleri → {@code {last_at, last_ok_at, last_by, last_summary}}. */
    public Map<Long, Map<String, Object>> stamps(String kind, Collection<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        List<Long> list = new ArrayList<>(new LinkedHashSet<>(ids));
        for (int i = 0; i < list.size(); i += 500) {
            List<Long> part = list.subList(i, Math.min(list.size(), i + 500));
            jdbc.query("SELECT target_id, last_at, last_ok_at, last_by, last_summary FROM recipient_test_stamps "
                            + "WHERE kind = :k AND target_id IN (:ids)",
                    new MapSqlParameterSource().addValue("k", kind).addValue("ids", part), rs -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("last_at", rs.getString("last_at"));
                        m.put("last_ok_at", rs.getString("last_ok_at"));
                        m.put("last_by", rs.getString("last_by"));
                        m.put("last_summary", rs.getString("last_summary"));
                        out.put(rs.getLong("target_id"), m);
                    });
        }
        return out;
    }

    /** Hedefli damga: önce UPDATE (son başarı yalnız başarıda ilerler), satır yoksa INSERT (yarış → UPDATE). */
    void stamp(String kind, long targetId, String at, String okAt, String by, String summary) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("k", kind).addValue("t", targetId).addValue("at", at)
                .addValue("ok", okAt).addValue("by", by).addValue("sum", summary);
        String upd = "UPDATE recipient_test_stamps SET last_at = :at, last_by = :by, last_summary = :sum, "
                + "last_ok_at = COALESCE(:ok, last_ok_at) WHERE kind = :k AND target_id = :t";
        try {
            if (jdbc.update(upd, p) > 0) return;
            try {
                jdbc.update("INSERT INTO recipient_test_stamps (kind, target_id, last_at, last_ok_at, last_by, last_summary) "
                        + "VALUES (:k, :t, :at, :ok, :by, :sum)", p);
            } catch (org.springframework.dao.DataIntegrityViolationException dup) {
                jdbc.update(upd, p);
            }
        } catch (RuntimeException e) {
            log.warn("Test postası damgası yazılamadı ({} #{}): {}", kind, targetId, e.toString());
        }
    }

    static String classOf(String status) {
        if (status == null) return "rejected";
        if (status.startsWith("SENT")) return "accepted";
        if (status.startsWith("QUEUED")) return "queued";
        if (status.startsWith("SKIPPED_DISABLED")) return "disabled";
        if (status.startsWith("SKIPPED") && status.toLowerCase(Locale.ROOT).contains("pasif")) return "inactive";
        return "rejected";
    }

    static String summaryOf(Map<String, Integer> counts) {
        StringBuilder sb = new StringBuilder();
        for (var e : counts.entrySet()) {
            if (e.getValue() == 0) continue;
            if (!sb.isEmpty()) sb.append(',');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** Virgül, noktalı virgül ya da boşlukla ayrılmış adresler (takım adresi ve grup listesi biçimi); büyük-küçük harf duyarsız tekil. */
    static List<String> parse(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        String text = raw.length() > 200_000 ? raw.substring(0, 200_000) : raw;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String e : text.split("[,;\\s]+")) {
            String t = e.strip();
            if (!t.isEmpty() && seen.add(t.toLowerCase(Locale.ROOT))) out.add(t);
            if (out.size() >= 1000) break;
        }
        return out;
    }

    private boolean inactiveOnly(String addr) {
        try {
            return inactiveGuard != null && inactiveGuard.isInactiveOnlyEmail(addr);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static MailDoc.Mail build(boolean group, String label, String teamName, String actorName) {
        MailDoc d = MailDoc.create("Test postası").preheader("Bu bir test postasıdır — işlem gerekmez").kicker("Bildirim testi");
        d.badges(Badge.tint("TEST", Tone.INFO), Badge.outline("Site Monitor"));
        String what = group ? "\"" + label + "\" bildirim grubu" : "\"" + label + "\" takımının e-posta adresi";
        d.title("Bu bir test postasıdır",
                (actorName == null || actorName.isBlank() ? "Bir yönetici" : actorName) + ", Site Monitor'de " + what
                        + (teamName != null && !teamName.isBlank() && group ? " (" + teamName + ")" : "")
                        + " için test postası gönderdi. Bu postayı aldıysanız alarm postaları da bu adrese ulaşır; bir işlem "
                        + "yapmanız gerekmez.");
        String why = "Bu e-posta, adresiniz bir Site Monitor bildirim alıcısı olduğu ve bir yönetici teslimatı denediği için "
                + "gönderildi.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — bildirim testi", "Site Monitor");
        return d.build();
    }

    private void saveLog(String name, String to, String subject, String trigger, String status) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(clip(name == null ? "" : name, 255));
            n.setRecipientEmail(to);
            n.setRecipientRole("TEST");
            n.setSubject(clip(subject, 500));
            n.setEmailStatus(clip(status, 250));
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(trigger);
            n.setEmailFrom(email.getEmailFrom());
            logs.save(n);
        } catch (RuntimeException e) {
            log.warn("Test postası günlüğü yazılamadı: {}", e.getMessage());
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
