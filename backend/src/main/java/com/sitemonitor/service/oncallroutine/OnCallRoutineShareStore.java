package com.sitemonitor.service.oncallroutine;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineStore.fit;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineStore.lng;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineStore.marks;

/**
 * "Kişiye bildir" veri erişimi (2026-12-02) — gönderimler, alıcı satırları, sorun yanıtları. Kurallar
 * {@link OnCallRoutineStore} ile aynı: yeni satır INSERT, var olan satırın her güncellemesi hedefli KOŞULLU UPDATE (durum /
 * damga CAS'ı — iki pod aynı alıcıya iki kez göndermez). Her okuma sınırlıdır ({@code LIMIT}). İşlem sınırını çağıran çizer.
 */
@Component
public class OnCallRoutineShareStore {

    /** Alıcı satırı durumları. */
    public static final String R_PENDING = "PENDING";
    public static final String R_SENDING = "SENDING";
    public static final String R_DONE = "DONE";
    public static final String R_UNKNOWN = "UNKNOWN";
    /** Kanal durumları. */
    public static final String C_PENDING = "PENDING";
    public static final String C_WAIT = "WAIT";
    public static final String C_SENDING = "SENDING";
    public static final String C_SENT = "SENT";
    public static final String C_QUEUED = "QUEUED";
    public static final String C_SKIPPED = "SKIPPED";
    public static final String C_FAILED = "FAILED";
    public static final String C_UNKNOWN = "UNKNOWN";
    public static final String C_MUTED = "MUTED";

    private final JdbcTemplate jdbc;

    /** Her ifade en çok bu kadar (sn) — kilit / yavaş disk beklemesi isteği ya da gönderim işini süresiz tutmaz (2026-12-24). */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    public OnCallRoutineShareStore(JdbcTemplate jdbc) {
        this.jdbc = com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_SECONDS);
    }

    /** Test: ifadelerin koştuğu şablon (sorgu sınırı doğrulaması). */
    JdbcTemplate jdbcForTest() {
        return jdbc;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gönderim
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record ShareRow(Long id, Long teamId, String kind, String sourceKind, Long problemId, Long itemId, String taskId,
                           String day, String title, String severity, String excerpt, String message, Long commentId,
                           String refKey, Long senderId, String senderName, String createdAt) { }

    private static final String SHARE_COLS = "id, team_id, kind, source_kind, problem_id, item_id, task_id, routine_day, title, "
            + "severity, excerpt, message, comment_id, ref_key, sender_id, sender_name, created_at";

    private static final RowMapper<ShareRow> SHARE = (rs, n) -> new ShareRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("kind"), rs.getString("source_kind"), lng(rs, "problem_id"), lng(rs, "item_id"), rs.getString("task_id"),
            rs.getString("routine_day"), rs.getString("title"), rs.getString("severity"), rs.getString("excerpt"),
            rs.getString("message"), lng(rs, "comment_id"), rs.getString("ref_key"), lng(rs, "sender_id"),
            rs.getString("sender_name"), rs.getString("created_at"));

    public Long insertShare(Long teamId, String kind, String sourceKind, Long problemId, Long itemId, String taskId, String day,
                            String title, String severity, String excerpt, String message, Long commentId, String refKey,
                            Long senderId, String senderName, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_shares (team_id, kind, source_kind, problem_id, "
                    + "item_id, task_id, routine_day, title, severity, excerpt, message, comment_id, ref_key, sender_id, sender_name, "
                    + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", new String[] {"id"});
            ps.setLong(1, teamId);
            ps.setString(2, kind);
            ps.setString(3, sourceKind);
            ps.setObject(4, problemId);
            ps.setObject(5, itemId);
            ps.setString(6, taskId);
            ps.setString(7, day);
            ps.setString(8, fit(title, 300));
            ps.setString(9, severity);
            ps.setString(10, fit(excerpt, OnCallRoutineCodes.SHARE_EXCERPT_MAX));
            ps.setString(11, fit(message, OnCallRoutineCodes.SHARE_MESSAGE_MAX));
            ps.setObject(12, commentId);
            ps.setString(13, fit(refKey, 80));
            ps.setObject(14, senderId);
            ps.setString(15, fit(senderName, 200));
            ps.setString(16, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public ShareRow share(Long id) {
        List<ShareRow> l = jdbc.query("SELECT " + SHARE_COLS + " FROM oncall_routine_shares WHERE id = ?", SHARE, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public Map<Long, ShareRow> shares(Collection<Long> ids) {
        Map<Long, ShareRow> out = new HashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        for (ShareRow r : jdbc.query("SELECT " + SHARE_COLS + " FROM oncall_routine_shares WHERE id IN (" + marks(ids.size()) + ")",
                SHARE, ids.toArray())) {
            out.put(r.id(), r);
        }
        return out;
    }

    /** Gönderenin {@code since}'ten bu yana ELLE bildirimleri (SHARE) — saatlik sınırın küme geneli sayımı. */
    public List<String> shareStampsSince(Long senderId, String since, int limit) {
        if (senderId == null) return List.of();
        return jdbc.queryForList("SELECT created_at FROM oncall_routine_shares WHERE sender_id = ? AND kind = 'SHARE' "
                + "AND created_at >= ? ORDER BY created_at LIMIT ?", String.class, senderId, since, limit);
    }

    /**
     * Aynı kaynağın aynı alıcıya {@code since}'ten bu yana elle bildirildiği kullanıcılar (tekrar sınırı). Kaynak: sorun
     * ({@code problem_id}), görev notu ({@code item_id}) ya da gün notu (takım + gün).
     */
    public Set<Long> recentlyNotified(String sourceKind, Long problemId, Long itemId, Long teamId, String day,
                                      Collection<Long> userIds, String since) {
        Set<Long> out = new HashSet<>();
        if (userIds == null || userIds.isEmpty()) return out;
        String cond;
        List<Object> args = new ArrayList<>();
        switch (sourceKind) {
            case OnCallRoutineCodes.SRC_PROBLEM -> {
                cond = "s.problem_id = ?";
                args.add(problemId);
            }
            case OnCallRoutineCodes.SRC_ITEM_NOTE -> {
                cond = "s.item_id = ? AND s.source_kind = 'ITEM_NOTE'";
                args.add(itemId);
            }
            default -> {
                cond = "s.team_id = ? AND s.routine_day = ? AND s.source_kind = 'DAY_NOTE'";
                args.add(teamId);
                args.add(day);
            }
        }
        args.add(since);
        args.addAll(userIds);
        jdbc.query("SELECT DISTINCT r.user_id FROM oncall_routine_share_recipients r JOIN oncall_routine_shares s "
                + "ON s.id = r.share_id WHERE s.kind = 'SHARE' AND " + cond + " AND s.created_at >= ? AND r.user_id IN ("
                + marks(userIds.size()) + ")", (ResultSet rs) -> {
                    Long id = lng(rs, "user_id");
                    if (id != null) out.add(id);
                }, args.toArray());
        return out;
    }

    /** Sorunun ÇÖZÜLDÜ bildirimi bu anahtarla zaten kuruldu mu (bir kez kuralı). */
    public boolean existsShare(Long problemId, String kind, String refKey) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_shares WHERE problem_id = ? AND kind = ? AND ref_key = ?",
                Integer.class, problemId, kind, refKey);
        return n != null && n > 0;
    }

    /** Sorunda daha önce elle bildirilmiş ya da atanmış kişiler (yanıt / çözüldü alıcıları): [user_id, user_name, external]. */
    public List<Object[]> priorRecipients(Long problemId, int limit) {
        List<Object[]> out = new ArrayList<>();
        jdbc.query("SELECT user_id, MAX(user_name) AS user_name, MIN(CASE WHEN external THEN 1 ELSE 0 END) AS ext "
                + "FROM oncall_routine_share_recipients WHERE problem_id = ? AND kind IN ('SHARE', 'ASSIGN') "
                + "GROUP BY user_id ORDER BY MIN(id) LIMIT ?", (ResultSet rs) -> {
                    out.add(new Object[] {lng(rs, "user_id"), rs.getString("user_name"), rs.getInt("ext") == 1});
                }, problemId, limit);
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Alıcı satırları
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record RecipientRow(Long id, Long shareId, Long teamId, String kind, Long problemId, Long userId, String userName,
                               boolean external, String state, String mailState, String mailReason, String mailStatus,
                               String mailDueAt, String mailAt, Long mailLogId, String pushState, String pushReason,
                               String seenAt, String remindedAt, String remindState, String claimedAt, String createdAt) { }

    private static final String RCPT_COLS = "id, share_id, team_id, kind, problem_id, user_id, user_name, external, state, "
            + "mail_state, mail_reason, mail_status, mail_due_at, mail_at, mail_log_id, push_state, push_reason, seen_at, "
            + "reminded_at, remind_state, claimed_at, created_at";

    private static final RowMapper<RecipientRow> RCPT = (rs, n) -> new RecipientRow(lng(rs, "id"), lng(rs, "share_id"),
            lng(rs, "team_id"), rs.getString("kind"), lng(rs, "problem_id"), lng(rs, "user_id"), rs.getString("user_name"),
            Boolean.TRUE.equals(rs.getObject("external", Boolean.class)), rs.getString("state"), rs.getString("mail_state"),
            rs.getString("mail_reason"), rs.getString("mail_status"), rs.getString("mail_due_at"), rs.getString("mail_at"),
            lng(rs, "mail_log_id"), rs.getString("push_state"), rs.getString("push_reason"), rs.getString("seen_at"),
            rs.getString("reminded_at"), rs.getString("remind_state"), rs.getString("claimed_at"), rs.getString("created_at"));

    public Long insertRecipient(Long shareId, Long teamId, String kind, Long problemId, Long userId, String userName,
                                boolean external, String mailState, String mailReason, String mailDueAt, String pushState,
                                String pushReason, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_share_recipients (share_id, team_id, kind, "
                    + "problem_id, user_id, user_name, external, state, mail_state, mail_reason, mail_due_at, push_state, push_reason, "
                    + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?)", new String[] {"id"});
            ps.setLong(1, shareId);
            ps.setLong(2, teamId);
            ps.setString(3, kind);
            ps.setObject(4, problemId);
            ps.setLong(5, userId);
            ps.setString(6, fit(userName, 200));
            ps.setBoolean(7, external);
            ps.setString(8, mailState);
            ps.setString(9, mailReason);
            ps.setString(10, mailDueAt);
            ps.setString(11, pushState);
            ps.setString(12, pushReason);
            ps.setString(13, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public RecipientRow recipient(Long id) {
        List<RecipientRow> l = jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE id = ?", RCPT, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<RecipientRow> recipientsOfShares(Collection<Long> shareIds) {
        if (shareIds == null || shareIds.isEmpty()) return List.of();
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE share_id IN ("
                + marks(shareIds.size()) + ") ORDER BY id", RCPT, shareIds.toArray());
    }

    /** Gönderilmeyi bekleyen satırlar (eskiden yeniye, sınırlı). */
    public List<RecipientRow> pending(long afterId, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE state = 'PENDING' AND id > ? "
                + "ORDER BY id LIMIT ?", RCPT, afterId, limit);
    }

    public boolean existsPending() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_share_recipients "
                + "WHERE state = 'PENDING' LIMIT 1) x", Integer.class);
        return n != null && n > 0;
    }

    /** İddia: PENDING → SENDING (yalnız bu pod gönderir). */
    public int claim(Long id, String at, String by) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'SENDING', claimed_at = ?, claimed_by = ? "
                + "WHERE id = ? AND state = 'PENDING'", at, fit(by, 120), id);
    }

    /** Gönderim sonucu — yalnız bu iddia hâlâ yerindeyse. {@code mailState} WAIT kalırsa yanıt özeti gönderir. */
    public int finish(Long id, String claimedAt, String mailState, String mailReason, String mailStatus, String mailAt,
                      Long mailLogId, String pushState, String pushReason, String at) {
        return finish(id, claimedAt, mailState, mailReason, mailStatus, mailAt, mailLogId, pushState, pushReason, null, at);
    }

    /**
     * Gönderim sonucu + hatırlatma kararı ({@code remindState}: {@link #REMIND_NO_ACCESS} — alıcı paylaşılan öğeyi açamaz,
     * hatırlatma üretilmez; null = karar yok). Satırda daha önce yazılmış bir hatırlatma durumu (ör. yeniden atamada
     * {@link #REMIND_SKIPPED}) ezilmez.
     */
    public int finish(Long id, String claimedAt, String mailState, String mailReason, String mailStatus, String mailAt,
                      Long mailLogId, String pushState, String pushReason, String remindState, String at) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'DONE', mail_state = ?, mail_reason = ?, "
                + "mail_status = ?, mail_at = ?, mail_log_id = ?, push_state = ?, push_reason = ?, "
                + "remind_state = COALESCE(remind_state, ?), finished_at = ? "
                + "WHERE id = ? AND state = 'SENDING' AND claimed_at = ?", mailState, mailReason, fit(mailStatus, 255), mailAt,
                mailLogId, pushState, pushReason, remindState, at, id, claimedAt);
    }

    public List<RecipientRow> staleSending(String before, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE state = 'SENDING' "
                + "AND claimed_at < ? ORDER BY id LIMIT ?", RCPT, before, limit);
    }

    public boolean existsStale(String before) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_share_recipients WHERE "
                + "(state = 'SENDING' AND claimed_at < ?) OR (mail_state = 'SENDING' AND mail_at < ?) "
                + "OR (remind_state = 'SENDING' AND reminded_at < ?) LIMIT 1) x", Integer.class, before, before, before);
        return n != null && n > 0;
    }

    /**
     * Yarıda kalmış iddia → UNKNOWN. E-postası özet bekleyen (WAIT — hiç denenmemiş) satırın {@code mail_state}'i de UNKNOWN
     * olur: aksi hâlde satır sonsuza dek WAIT kalır ve bayat {@code mail_due_at}'i yeni yanıtların 10 dakikalık aralığını bozar.
     */
    public int markUnknown(Long id, String claimedAt, String at) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'UNKNOWN', "
                + "mail_state = CASE WHEN mail_state = 'WAIT' THEN 'UNKNOWN' ELSE mail_state END, finished_at = ? "
                + "WHERE id = ? AND state = 'SENDING' AND claimed_at = ?", at, id, claimedAt);
    }

    // ── Yanıt e-postası özeti (Z5) ───────────────────────────────────────────────────────────

    /**
     * Özet bekleyen satırın TEK durum koşulu: e-posta WAIT ve ana gönderim bitti (DONE). Hem özet kuyruğu
     * ({@link #dueDigests}) hem bekleyen özet zamanı ({@link #waitingReplyDue}) bunu kullanır — yarıda kalmış (UNKNOWN) bir
     * satır özeti ne tetikler ne de yeni yanıtın zamanını belirler.
     */
    static final String DIGEST_WAITING = "kind = 'REPLY' AND mail_state = 'WAIT' AND state = 'DONE'";

    /** Kişinin bu sorun için son YANIT e-postası anı (gönderilen / kuyruğa alınan / gönderilmekte olan); yoksa null. */
    public String lastReplyMailAt(Long problemId, Long userId, String since) {
        List<String> l = jdbc.queryForList("SELECT MAX(mail_at) FROM oncall_routine_share_recipients WHERE kind = 'REPLY' "
                + "AND problem_id = ? AND user_id = ? AND mail_state IN ('SENT', 'QUEUED', 'SENDING') AND mail_at >= ?",
                String.class, problemId, userId, since);
        return l.isEmpty() ? null : l.get(0);
    }

    /**
     * Henüz ana gönderimi bitmemiş (PENDING / SENDING) ama özete girecek yanıt satırı — son {@code recentSince}'ten beri
     * yazılmışsa canlı sayılır (inceleme #9: hızlı iki yanıtın ikincisi birincinin ana gönderimi bitmeden yazılınca ayrı
     * zaman alıyor, birinci tek başına postalanıp ikincisi saniyeler sonra ikinci posta oluyordu). Daha eski satır yarıda
     * kalmış sayılır (15 dk sonra UNKNOWN olur) — ne yeni yanıtın zamanını belirler ne özeti bekletir.
     */
    static final String REPLY_PENDING_SIBLING = "kind = 'REPLY' AND mail_state = 'WAIT' AND state IN ('PENDING', 'SENDING') "
            + "AND created_at >= ?";

    /**
     * Kişinin bu sorun için bekleyen (WAIT) yanıt özeti zamanı; yoksa null. Ana gönderimi bitmiş satırlar
     * ({@link #DIGEST_WAITING}) ile son {@code recentSince}'ten beri yazılmış, ana gönderimi süren satırlar
     * ({@link #REPLY_PENDING_SIBLING}) birlikte sayılır — yeni yanıt o gruba katılır.
     */
    public String waitingReplyDue(Long problemId, Long userId, String recentSince) {
        List<String> l = jdbc.queryForList("SELECT MIN(mail_due_at) FROM oncall_routine_share_recipients WHERE problem_id = ? "
                + "AND user_id = ? AND ((" + DIGEST_WAITING + ") OR (" + REPLY_PENDING_SIBLING + "))", String.class, problemId,
                userId, recentSince);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Grubun ana gönderimi süren canlı bir yanıt satırı var mı ({@link #REPLY_PENDING_SIBLING}) — özet onu bekler. */
    public boolean pendingReplySibling(Long problemId, Long userId, String recentSince) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_share_recipients WHERE problem_id = ? "
                + "AND user_id = ? AND " + REPLY_PENDING_SIBLING + " LIMIT 1) x", Integer.class, problemId, userId, recentSince);
        return n != null && n > 0;
    }

    /** Özet bekleyen satırların zamanını ileri alır (son yanıt postasından 10 dk dolmadan ikinci posta gitmesin). */
    public int postponeDigestIds(Collection<Long> ids, String due) {
        if (ids == null || ids.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(due);
        args.addAll(ids);
        return jdbc.update("UPDATE oncall_routine_share_recipients SET mail_due_at = ? WHERE id IN (" + marks(ids.size())
                + ") AND " + DIGEST_WAITING, args.toArray());
    }

    /** Zamanı gelmiş özet satırları (yalnız ana gönderimi bitmiş — DONE — satırlar). */
    public List<RecipientRow> dueDigests(String now, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE " + DIGEST_WAITING
                + " AND mail_due_at <= ? ORDER BY id LIMIT ?", RCPT, now, limit);
    }

    public boolean existsDueDigest(String now) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_share_recipients "
                + "WHERE " + DIGEST_WAITING + " AND mail_due_at <= ? LIMIT 1) x", Integer.class, now);
        return n != null && n > 0;
    }

    /** Özet iddiası: WAIT → SENDING ({@code mail_at} = iddia damgası). */
    public int claimDigest(Long id, String at) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET mail_state = 'SENDING', mail_at = ? "
                + "WHERE id = ? AND mail_state = 'WAIT'", at, id);
    }

    /** Bir kişi × sorun grubunun zamanı gelmiş özet satırları (yalnız kimlikler; en çok {@code limit}). */
    public List<Long> dueDigestIds(Long problemId, Long userId, String now, int limit) {
        return jdbc.queryForList("SELECT id FROM oncall_routine_share_recipients WHERE " + DIGEST_WAITING
                + " AND problem_id = ? AND user_id = ? AND mail_due_at <= ? ORDER BY id LIMIT ?", Long.class, problemId, userId,
                now, limit);
    }

    /**
     * Grup iddiası — TEK koşullu UPDATE: verilen satırların hâlâ özet bekleyenleri SENDING olur ({@code mail_at} = iddia
     * damgası). Çağıran sorun satırının kilidini tutar (iki pod aynı grubu bölüştürüp iki posta üretmesin).
     */
    public int claimDigestIds(Collection<Long> ids, String at) {
        if (ids == null || ids.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(at);
        args.addAll(ids);
        return jdbc.update("UPDATE oncall_routine_share_recipients SET mail_state = 'SENDING', mail_at = ? WHERE id IN ("
                + marks(ids.size()) + ") AND " + DIGEST_WAITING, args.toArray());
    }

    /** Verilen kimliklerden bu iddiayla SENDING olanlar (iddia sayısı kimlik sayısından azsa kimin alındığını bulur). */
    public List<RecipientRow> claimedDigestRows(Collection<Long> ids, String at) {
        if (ids == null || ids.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(ids);
        args.add(at);
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE id IN (" + marks(ids.size())
                + ") AND mail_state = 'SENDING' AND mail_at = ? ORDER BY id", RCPT, args.toArray());
    }

    public List<RecipientRow> recipientsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE id IN (" + marks(ids.size())
                + ") ORDER BY id", RCPT, ids.toArray());
    }

    public int finishDigest(Long id, String claimedAt, String mailState, String mailReason, String mailStatus, Long mailLogId) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET mail_state = ?, mail_reason = ?, mail_status = ?, "
                + "mail_log_id = ? WHERE id = ? AND mail_state = 'SENDING' AND mail_at = ?", mailState, mailReason,
                fit(mailStatus, 255), mailLogId, id, claimedAt);
    }

    public List<RecipientRow> staleDigests(String before, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE mail_state = 'SENDING' "
                + "AND mail_at < ? ORDER BY id LIMIT ?", RCPT, before, limit);
    }

    public int markDigestUnknown(Long id, String claimedAt) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET mail_state = 'UNKNOWN' "
                + "WHERE id = ? AND mail_state = 'SENDING' AND mail_at = ?", id, claimedAt);
    }

    // ── Hatırlatma (Z3) ──────────────────────────────────────────────────────────────────────

    /**
     * Hatırlatma adayları: elle bildirim ya da atama, ana gönderimi bitmiş, push'u kuyruğa alınmış, görülmemiş, henüz
     * hatırlatılmamış (ya da yalnız bakımda bekletilmiş), oluşturulma [{@code after}, {@code before}] içinde.
     */
    public List<RecipientRow> remindCandidates(String after, String before, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE kind IN ('SHARE', 'ASSIGN') "
                + "AND state = 'DONE' AND push_state = 'SENT' AND seen_at IS NULL AND reminded_at IS NULL "
                + "AND (remind_state IS NULL OR remind_state = 'MUTED') AND created_at >= ? AND created_at <= ? ORDER BY id LIMIT ?",
                RCPT, after, before, limit);
    }

    public boolean existsRemindCandidate(String after, String before) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_share_recipients WHERE kind IN "
                + "('SHARE', 'ASSIGN') AND state = 'DONE' AND push_state = 'SENT' AND seen_at IS NULL AND reminded_at IS NULL "
                + "AND (remind_state IS NULL OR remind_state = 'MUTED') AND created_at >= ? AND created_at <= ? LIMIT 1) x",
                Integer.class, after, before);
        return n != null && n > 0;
    }

    /** Hatırlatma iddiası — tek kez: görülmemiş ve hatırlatılmamışsa. */
    public int claimReminder(Long id, String at) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET reminded_at = ?, remind_state = 'SENDING' WHERE id = ? "
                + "AND reminded_at IS NULL AND seen_at IS NULL AND (remind_state IS NULL OR remind_state = 'MUTED')", at, id);
    }

    public int finishReminder(Long id, String claimedAt, String state) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET remind_state = ? WHERE id = ? AND remind_state = 'SENDING' "
                + "AND reminded_at = ?", state, id, claimedAt);
    }

    /** Bakım susturması: hatırlatma beklemeye alınır (iz TEK kez — 1 dönen çağıran yazar). */
    public int markReminderMuted(Long id) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET remind_state = 'MUTED' WHERE id = ? "
                + "AND remind_state IS NULL AND reminded_at IS NULL", id);
    }

    /** Hatırlatma artık anlamsız (sorun çözüldü / atama başkasına geçti / sorun yok): gönderilmez. */
    public static final String REMIND_SKIPPED = "SKIPPED";
    /** Alıcı paylaşılan öğeyi açamaz (takım dışı — postada bağlantı yok —, modül gizli ya da okuma izni yok): hatırlatılmaz. */
    public static final String REMIND_NO_ACCESS = "NO_ACCESS";

    /** Tek satırın hatırlatmasını kapatır — yalnız henüz hatırlatılmamış ve görülmemişse (iki pod → tek değişiklik). */
    public int skipReminder(Long id, String state) {
        return jdbc.update("UPDATE oncall_routine_share_recipients SET remind_state = ? WHERE id = ? AND reminded_at IS NULL "
                + "AND seen_at IS NULL AND (remind_state IS NULL OR remind_state = 'MUTED')", state, id);
    }

    /**
     * Sorunun bekleyen (henüz hatırlatılmamış) hatırlatmalarını kapatır — yeniden atamada eski ASSIGN satırları, çözümde
     * SHARE + ASSIGN satırları. {@code idx_orsr_problem} ile okunur.
     */
    public int skipRemindersOfProblem(Long problemId, Collection<String> kinds) {
        if (problemId == null || kinds == null || kinds.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(REMIND_SKIPPED);
        args.add(problemId);
        args.addAll(kinds);
        return jdbc.update("UPDATE oncall_routine_share_recipients SET remind_state = ? WHERE problem_id = ? AND kind IN ("
                + marks(kinds.size()) + ") AND reminded_at IS NULL AND seen_at IS NULL "
                + "AND (remind_state IS NULL OR remind_state = 'MUTED')", args.toArray());
    }

    /** Hatırlatma kararı için sorunların durumu ve sorumlusu: id → [status, assignee_id]; silinmiş sorun listede yok. */
    public Map<Long, Object[]> problemStates(Collection<Long> problemIds) {
        Map<Long, Object[]> out = new HashMap<>();
        if (problemIds == null || problemIds.isEmpty()) return out;
        jdbc.query("SELECT id, status, assignee_id FROM oncall_routine_problems WHERE id IN (" + marks(problemIds.size()) + ")",
                (ResultSet rs) -> {
                    out.put(lng(rs, "id"), new Object[] {rs.getString("status"), lng(rs, "assignee_id")});
                }, problemIds.toArray());
        return out;
    }

    public List<RecipientRow> staleReminders(String before, int limit) {
        return jdbc.query("SELECT " + RCPT_COLS + " FROM oncall_routine_share_recipients WHERE remind_state = 'SENDING' "
                + "AND reminded_at < ? ORDER BY id LIMIT ?", RCPT, before, limit);
    }

    // ── Gördüm (Z3) + gelen kutusu ───────────────────────────────────────────────────────────

    /** Kişinin kendi satırlarını görüldü yapar (yalnız SHARE / ASSIGN, yalnız görülmemiş olanlar). */
    public int markSeen(Long userId, Collection<Long> ids, String at) {
        if (userId == null || ids == null || ids.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(at);
        args.add(userId);
        args.addAll(ids);
        return jdbc.update("UPDATE oncall_routine_share_recipients SET seen_at = ? WHERE user_id = ? AND seen_at IS NULL "
                + "AND kind IN ('SHARE', 'ASSIGN') AND id IN (" + marks(ids.size()) + ")", args.toArray());
    }

    public int markSeenForProblem(Long userId, Long problemId, String at) {
        if (userId == null || problemId == null) return 0;
        return jdbc.update("UPDATE oncall_routine_share_recipients SET seen_at = ? WHERE user_id = ? AND problem_id = ? "
                + "AND seen_at IS NULL AND kind IN ('SHARE', 'ASSIGN')", at, userId, problemId);
    }

    public record InboxRow(Long id, Long shareId, Long teamId, String kind, String sourceKind, Long problemId, String taskId,
                           String day, String title, String severity, String excerpt, String message, String senderName,
                           boolean external, String seenAt, String createdAt) { }

    /** Kişiye iletilen bildirimler (SHARE / ASSIGN), en yeni önce. {@code unseenOnly}: yalnız görülmemiş. */
    public List<InboxRow> inbox(Long userId, boolean unseenOnly, String since, int limit) {
        if (userId == null) return List.of();
        RowMapper<InboxRow> m = (rs, n) -> new InboxRow(lng(rs, "id"), lng(rs, "share_id"), lng(rs, "team_id"),
                rs.getString("kind"), rs.getString("source_kind"), lng(rs, "problem_id"), rs.getString("task_id"),
                rs.getString("routine_day"), rs.getString("title"), rs.getString("severity"), rs.getString("excerpt"),
                rs.getString("message"), rs.getString("sender_name"), Boolean.TRUE.equals(rs.getObject("external", Boolean.class)),
                rs.getString("seen_at"), rs.getString("created_at"));
        return jdbc.query("SELECT r.id, r.share_id, r.team_id, r.kind, s.source_kind, r.problem_id, s.task_id, s.routine_day, "
                + "s.title, s.severity, s.excerpt, s.message, s.sender_name, r.external, r.seen_at, r.created_at "
                + "FROM oncall_routine_share_recipients r JOIN oncall_routine_shares s ON s.id = r.share_id "
                + "WHERE r.user_id = ? AND r.kind IN ('SHARE', 'ASSIGN') AND r.created_at >= ?"
                + (unseenOnly ? " AND r.seen_at IS NULL" : "") + " ORDER BY r.id DESC LIMIT ?", m, userId, since, limit);
    }

    public int countUnseen(Long userId, String since) {
        if (userId == null) return 0;
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_share_recipients WHERE user_id = ? "
                + "AND kind IN ('SHARE', 'ASSIGN') AND seen_at IS NULL AND created_at >= ?", Integer.class, userId, since);
        return n == null ? 0 : n;
    }

    // ── Sorun kartı ──────────────────────────────────────────────────────────────────────────

    /** Kart satırı: sorunun bildirildiği / atandığı kişi (kişi başına en yeni satır). */
    public record CardRecipient(Long id, Long problemId, Long userId, String userName, boolean external, String kind,
                                String seenAt, String createdAt) { }

    /**
     * Sorunların elle bildirim + atama alıcıları — sorun + kişi başına EN YENİ satır, sorun başına en çok {@code perProblem}
     * kişi (en yeni kişiler). Tek sorgu, sıralama veritabanında (pencere işlevleri): çok bildirilen bir sorun ya da aynı kişiye
     * defalarca bildirim başka sorunların / kişilerin satırlarını dışarıda BIRAKMAZ (eski "en yeni N satır" sınırı bırakıyordu
     * — kart "kimseye bildirilmedi" gösteriyordu). {@code idx_orsr_problem (problem_id, id)} ile okunur.
     */
    public List<CardRecipient> cardRecipients(Collection<Long> problemIds, int perProblem) {
        if (problemIds == null || problemIds.isEmpty() || perProblem <= 0) return List.of();
        RowMapper<CardRecipient> m = (rs, n) -> new CardRecipient(lng(rs, "id"), lng(rs, "problem_id"), lng(rs, "user_id"),
                rs.getString("user_name"), Boolean.TRUE.equals(rs.getObject("external", Boolean.class)), rs.getString("kind"),
                rs.getString("seen_at"), rs.getString("created_at"));
        return jdbc.query("SELECT id, problem_id, user_id, user_name, external, kind, seen_at, created_at FROM ("
                + "SELECT x.*, ROW_NUMBER() OVER (PARTITION BY x.problem_id ORDER BY x.id DESC) AS rp FROM ("
                + "SELECT id, problem_id, user_id, user_name, external, kind, seen_at, created_at, "
                + "ROW_NUMBER() OVER (PARTITION BY problem_id, user_id ORDER BY id DESC) AS ru "
                + "FROM oncall_routine_share_recipients WHERE kind IN ('SHARE', 'ASSIGN') AND problem_id IN ("
                + marks(problemIds.size()) + ")) x WHERE x.ru = 1) y WHERE y.rp <= ? ORDER BY id DESC LIMIT ?",
                m, concat(problemIds, perProblem, (long) problemIds.size() * perProblem));
    }

    /** Sorun → kişinin görülmemiş satır sayısı. */
    public Map<Long, Integer> unseenByProblem(Long userId, Collection<Long> problemIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (userId == null || problemIds == null || problemIds.isEmpty()) return out;
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(problemIds);
        jdbc.query("SELECT problem_id, COUNT(*) AS n FROM oncall_routine_share_recipients WHERE user_id = ? AND seen_at IS NULL "
                + "AND kind IN ('SHARE', 'ASSIGN') AND problem_id IN (" + marks(problemIds.size()) + ") GROUP BY problem_id",
                (ResultSet rs) -> {
                    out.put(lng(rs, "problem_id"), rs.getInt("n"));
                }, args.toArray());
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yanıtlar (Z5)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record CommentRow(Long id, Long problemId, Long teamId, String body, Long authorId, String authorName,
                             String createdAt) { }

    private static final String COMMENT_COLS = "id, problem_id, team_id, body, author_id, author_name, created_at";

    private static final RowMapper<CommentRow> COMMENT = (rs, n) -> new CommentRow(lng(rs, "id"), lng(rs, "problem_id"),
            lng(rs, "team_id"), rs.getString("body"), lng(rs, "author_id"), rs.getString("author_name"), rs.getString("created_at"));

    public Long insertComment(Long problemId, Long teamId, String body, Long authorId, String authorName, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_problem_comments (problem_id, team_id, body, "
                    + "author_id, author_name, created_at) VALUES (?, ?, ?, ?, ?, ?)", new String[] {"id"});
            ps.setLong(1, problemId);
            ps.setLong(2, teamId);
            ps.setString(3, body);
            ps.setObject(4, authorId);
            ps.setString(5, fit(authorName, 200));
            ps.setString(6, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public CommentRow comment(Long id) {
        List<CommentRow> l = jdbc.query("SELECT " + COMMENT_COLS + " FROM oncall_routine_problem_comments WHERE id = ?", COMMENT, id);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Sorunun yanıtları, eskiden yeniye (en yeni {@code limit} tanesi). */
    public List<CommentRow> comments(Long problemId, int limit) {
        List<CommentRow> l = new ArrayList<>(jdbc.query("SELECT " + COMMENT_COLS + " FROM oncall_routine_problem_comments "
                + "WHERE problem_id = ? ORDER BY id DESC LIMIT ?", COMMENT, problemId, limit));
        java.util.Collections.reverse(l);
        return l;
    }

    public List<CommentRow> commentsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return jdbc.query("SELECT " + COMMENT_COLS + " FROM oncall_routine_problem_comments WHERE id IN (" + marks(ids.size())
                + ") ORDER BY id", COMMENT, ids.toArray());
    }

    public int countComments(Long problemId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problem_comments WHERE problem_id = ?", Integer.class,
                problemId);
        return n == null ? 0 : n;
    }

    public Map<Long, Integer> commentCounts(Collection<Long> problemIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (problemIds == null || problemIds.isEmpty()) return out;
        jdbc.query("SELECT problem_id, COUNT(*) AS n FROM oncall_routine_problem_comments WHERE problem_id IN ("
                + marks(problemIds.size()) + ") GROUP BY problem_id", (ResultSet rs) -> {
                    out.put(lng(rs, "problem_id"), rs.getInt("n"));
                }, problemIds.toArray());
        return out;
    }

    /** Yanıt silme — yalnız yazanın kendi yanıtı (koşullu). */
    public int deleteComment(Long id, Long authorId) {
        return jdbc.update("DELETE FROM oncall_routine_problem_comments WHERE id = ? AND author_id = ?", id, authorId);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kaynak + kişi arama
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Görev notu kaynağı: görev satırının takımı, görev, başlık, not, hedef gün. */
    public record ItemNote(Long id, Long teamId, String taskId, String title, String note, String dueDay) { }

    public ItemNote itemNote(Long itemId) {
        if (itemId == null) return null;
        List<ItemNote> l = jdbc.query("SELECT id, team_id, task_id, title, note, due_day FROM oncall_routine_items WHERE id = ?",
                (rs, n) -> new ItemNote(lng(rs, "id"), lng(rs, "team_id"), rs.getString("task_id"), rs.getString("title"),
                        rs.getString("note"), rs.getString("due_day")), itemId);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Takım dışı kişi araması için satır: [id, username, display_name, first_name, last_name, team_id]. */
    public record PersonHit(Long id, String username, String displayName, String firstName, String lastName, Long teamId) { }

    /**
     * Etkin kullanıcılar arasında ad / kullanıcı adı araması (küçük harfe çevrilmiş {@code LIKE}, joker kaçışlı; fotoğraf
     * sütunu okunmaz). E-posta PARÇASI eşleşmez (adres tahminiyle kişi listesi çıkarılmasın) — e-posta yalnız TAM adres
     * verilince (büyük / küçük harf duyarsız) eşleşir. En çok {@code limit} satır, ada göre.
     */
    public List<PersonHit> searchActiveUsers(String q, int limit) {
        String lower = q.toLowerCase(java.util.Locale.ROOT);
        String needle = "%" + likeEscape(lower) + "%";
        return jdbc.query("SELECT id, username, display_name, first_name, last_name, team_id FROM app_users WHERE active = TRUE "
                        + "AND (LOWER(display_name) LIKE ? ESCAPE '!' OR LOWER(username) LIKE ? ESCAPE '!' "
                        + "OR LOWER(TRIM(email)) = ?) ORDER BY display_name, username, id LIMIT ?",
                (rs, n) -> new PersonHit(lng(rs, "id"), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("first_name"), rs.getString("last_name"), lng(rs, "team_id")),
                needle, needle, lower.trim(), limit);
    }

    static String likeEscape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '!' || ch == '%' || ch == '_') b.append('!');
            b.append(ch);
        }
        return b.toString();
    }

    /** Kullanıcının bu takımdaki son 1 saatlik elle bildirim sayısı (seçici "kalan hak"). */
    public int sharesSince(Long senderId, String since) {
        if (senderId == null) return 0;
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_shares WHERE sender_id = ? AND kind = 'SHARE' "
                + "AND created_at >= ?", Integer.class, senderId, since);
        return n == null ? 0 : n;
    }

    // ── yardımcılar ──────────────────────────────────────────────────────────────────────────

    private static Object[] concat(Collection<Long> ids, Object... tail) {
        Object[] out = new Object[ids.size() + tail.length];
        int i = 0;
        for (Long id : ids) out[i++] = id;
        for (Object t : tail) out[i++] = t;
        return out;
    }
}
