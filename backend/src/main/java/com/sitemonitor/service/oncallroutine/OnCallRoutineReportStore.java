package com.sitemonitor.service.oncallroutine;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Nöbet rutinleri PAKET D veri erişimi (2026-12-11) — yönetici panosu, aylık rapor, denetim izi raporu ve görev etkinliği.
 * Hepsi SABİT sayıda gruplu sorgu (takım başına sorgu YOK); gün tablosu daima {@code team_id IN (…)} + gün aralığıyla okunur
 * ({@code uk_ord_team_day} dizini). Kendi {@code JdbcTemplate}'i 15 sn sorgu sınırıyla (zaman aşımsız sorgu yok).
 */
@Component
public class OnCallRoutineReportStore {

    /** Her ifade en çok bu kadar (sn) — kilit / yavaş disk beklemesi isteği ya da işi süresiz tutmaz. */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    private final JdbcTemplate jdbc;

    public OnCallRoutineReportStore(JdbcTemplate shared) {
        JdbcTemplate t = new JdbcTemplate(shared.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Uyum (gün satırları — gruplu)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Gruplu gün sayımı satırı: anahtar (takım + kova), durum, geç mi, adet. */
    public record StatusCount(Long teamId, String bucket, String status, boolean late, int n) { }

    private static final RowMapper<StatusCount> STATUS_COUNT = (rs, i) -> new StatusCount(OnCallRoutineStore.lng(rs, "team_id"),
            rs.getString("bucket"), rs.getString("status"), rs.getBoolean("late"), rs.getInt("n"));

    /**
     * Takımların {@code [from, toExcl)} aralığındaki gün satırları, kova = {@code cur} (gün ≥ {@code curFrom} ise "1", değilse
     * "0"). Türetilmiş tablo üzerinden gruplanır (H2 ve PostgreSQL aynı ifadeyi kabul eder).
     */
    public List<StatusCount> windowCounts(Collection<Long> teamIds, String curFrom, String from, String toExcl) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>();
        args.add(curFrom);
        args.addAll(teamIds);
        args.add(from);
        args.add(toExcl);
        return jdbc.query("SELECT team_id, bucket, status, late, COUNT(*) AS n FROM (SELECT team_id, "
                + "CASE WHEN routine_day >= ? THEN '1' ELSE '0' END AS bucket, status, completed_late AS late "
                + "FROM oncall_routine_days WHERE team_id IN (" + OnCallRoutineStore.marks(teamIds.size()) + ") "
                + "AND routine_day >= ? AND routine_day < ?) x GROUP BY team_id, bucket, status, late",
                STATUS_COUNT, args.toArray());
    }

    /** Haftalık kovalar (kova = {@code week_key}, hafta Pazartesi'si). */
    public List<StatusCount> weeklyCounts(Collection<Long> teamIds, String from, String toExcl) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(teamIds);
        args.add(from);
        args.add(toExcl);
        return jdbc.query("SELECT team_id, week_key AS bucket, status, completed_late AS late, COUNT(*) AS n "
                + "FROM oncall_routine_days WHERE team_id IN (" + OnCallRoutineStore.marks(teamIds.size()) + ") "
                + "AND routine_day >= ? AND routine_day < ? GROUP BY team_id, week_key, status, completed_late",
                STATUS_COUNT, args.toArray());
    }

    /** Tek kova (aralık) — aylık rapor ve yönetici özeti (kova sabit "m"). */
    public List<StatusCount> rangeCounts(Collection<Long> teamIds, String from, String toExcl) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(teamIds);
        args.add(from);
        args.add(toExcl);
        return jdbc.query("SELECT team_id, 'm' AS bucket, status, completed_late AS late, COUNT(*) AS n "
                + "FROM oncall_routine_days WHERE team_id IN (" + OnCallRoutineStore.marks(teamIds.size()) + ") "
                + "AND routine_day >= ? AND routine_day < ? GROUP BY team_id, status, completed_late",
                STATUS_COUNT, args.toArray());
    }

    /** Takım → önem → açık sorun adedi (tek gruplu sorgu, {@code idx_orp_team_status}). */
    public Map<Long, Map<String, Integer>> openProblemsBySeverity(Collection<Long> teamIds) {
        Map<Long, Map<String, Integer>> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        jdbc.query("SELECT team_id, severity, COUNT(*) AS n FROM oncall_routine_problems WHERE status = 'OPEN' AND team_id IN ("
                + OnCallRoutineStore.marks(teamIds.size()) + ") GROUP BY team_id, severity", (ResultSet rs) -> {
                    out.computeIfAbsent(OnCallRoutineStore.lng(rs, "team_id"), k -> new LinkedHashMap<>())
                            .merge(String.valueOf(rs.getString("severity")), rs.getInt("n"), Integer::sum);
                }, teamIds.toArray());
        return out;
    }

    /** Aralıkta açılan ve çözülen sorun sayısı: [opened, resolved] (iki sayım, tek ifade). */
    public int[] problemFlow(Long teamId, String from, String to) {
        int[] out = new int[2];
        jdbc.query("SELECT SUM(CASE WHEN routine_day >= ? AND routine_day <= ? THEN 1 ELSE 0 END) AS opened, "
                + "SUM(CASE WHEN status = 'RESOLVED' AND resolved_day >= ? AND resolved_day <= ? THEN 1 ELSE 0 END) AS resolved "
                + "FROM oncall_routine_problems WHERE team_id = ? AND ((routine_day >= ? AND routine_day <= ?) "
                + "OR (resolved_day >= ? AND resolved_day <= ?))", (ResultSet rs) -> {
                    out[0] = rs.getInt("opened");
                    out[1] = rs.getInt("resolved");
                }, from, to, from, to, teamId, from, to, from, to);
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Denetim izi (aralığın satırları)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Görev işareti satırı (denetim izi). */
    public record TrailItem(String day, String periodKind, String periodKey, String section, String title, String state,
                            String stateBy, String stateAt, String skipReason, String note, String noteBy, String noteAt,
                            String measureValue, Boolean measureAlert, String approvedBy, String approvedAt,
                            String evidenceJson, String signalsJson) {
        /** N-B öncesi biçim (kanıt / tik anı sinyalleri yok). */
        public TrailItem(String day, String periodKind, String periodKey, String section, String title, String state,
                         String stateBy, String stateAt, String skipReason, String note, String noteBy, String noteAt,
                         String measureValue, Boolean measureAlert, String approvedBy, String approvedAt) {
            this(day, periodKind, periodKey, section, title, state, stateBy, stateAt, skipReason, note, noteBy, noteAt,
                    measureValue, measureAlert, approvedBy, approvedAt, null, null);
        }

        /** Kalite alanları olmadan (eski çağıranlar / testler). */
        public TrailItem(String day, String periodKind, String periodKey, String section, String title, String state,
                         String stateBy, String stateAt, String skipReason, String note, String noteBy, String noteAt) {
            this(day, periodKind, periodKey, section, title, state, stateBy, stateAt, skipReason, note, noteBy, noteAt,
                    null, null, null, null);
        }
    }

    private static final String TRAIL_WHERE = "FROM oncall_routine_items WHERE team_id = ? AND due_day >= ? AND due_day <= ? "
            + "AND (state <> 'PENDING' OR note IS NOT NULL OR evidence_json IS NOT NULL)";

    public List<TrailItem> trailItems(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT due_day, period_kind, period_key, section_title, title, state, state_by_name, state_at, "
                + "skip_reason, note, note_by_name, note_at, measure_value, measure_alert, approved_by_name, approved_at, "
                + "evidence_json, signals_json " + TRAIL_WHERE + " ORDER BY due_day, id LIMIT ?",
                (rs, i) -> new TrailItem(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10),
                        rs.getString(11), rs.getString(12), rs.getString(13), (Boolean) rs.getObject(14),
                        rs.getString(15), rs.getString(16), rs.getString(17), rs.getString(18)), teamId, from, to, limit);
    }

    /** Aralıkta açılan ya da çözülen sorunlar (en çok {@code limit}, eski önce). */
    public List<OnCallRoutineStore.ProblemRow> trailProblems(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT id, team_id, routine_day, item_id, task_id, task_title, section_title, severity, status, note, "
                + "resolution_note, incident_record_id, created_by_id, created_by_name, created_at, updated_by_name, updated_at, "
                + "resolved_by_id, resolved_by_name, resolved_at, resolved_day, version, assignee_id, assignee_name "
                + "FROM oncall_routine_problems WHERE team_id = ? AND ((routine_day >= ? AND routine_day <= ?) "
                + "OR (resolved_day >= ? AND resolved_day <= ?)) ORDER BY routine_day, id LIMIT ?",
                (rs, i) -> new OnCallRoutineStore.ProblemRow(OnCallRoutineStore.lng(rs, "id"), OnCallRoutineStore.lng(rs, "team_id"),
                        rs.getString("routine_day"), OnCallRoutineStore.lng(rs, "item_id"), rs.getString("task_id"),
                        rs.getString("task_title"), rs.getString("section_title"), rs.getString("severity"),
                        rs.getString("status"), rs.getString("note"), rs.getString("resolution_note"),
                        OnCallRoutineStore.lng(rs, "incident_record_id"), OnCallRoutineStore.lng(rs, "created_by_id"),
                        rs.getString("created_by_name"), rs.getString("created_at"), rs.getString("updated_by_name"),
                        rs.getString("updated_at"), OnCallRoutineStore.lng(rs, "resolved_by_id"),
                        rs.getString("resolved_by_name"), rs.getString("resolved_at"), rs.getString("resolved_day"),
                        OnCallRoutineStore.num(rs, "version"), OnCallRoutineStore.lng(rs, "assignee_id"),
                        rs.getString("assignee_name")),
                teamId, from, to, from, to, limit);
    }

    /** Denetim izine giren GÜN olayları (tamamlama, yeniden açma, sistem kapanışı, devralma, devir okundu). */
    public static final List<String> TRAIL_DAY_EVENT_KINDS = List.of(OnCallRoutineCodes.EV_DAY_COMPLETE,
            OnCallRoutineCodes.EV_DAY_REOPEN, OnCallRoutineCodes.EV_DAY_CLOSE, OnCallRoutineCodes.EV_TAKEOVER,
            OnCallRoutineCodes.EV_TAKEOVER_CLEAR, OnCallRoutineCodes.EV_HANDOVER_ACK);

    /** Gün olayı satırı (denetim izi): gün, tür, kişi adı (o anki), an (UTC), ayrıntı JSON'u. */
    public record TrailEvent(String day, String kind, String actorName, String at, String detailJson) { }

    /** Aralığın gün olayları (en çok {@code limit}, gün + kimlik sırasıyla; {@code idx_ore_team_day}). */
    public List<TrailEvent> trailEvents(Long teamId, String from, String to, int limit) {
        List<Object> args = new ArrayList<>();
        args.add(teamId);
        args.add(from);
        args.add(to);
        args.addAll(TRAIL_DAY_EVENT_KINDS);
        args.add(limit);
        return jdbc.query("SELECT routine_day, kind, actor_name, at, detail_json FROM oncall_routine_events WHERE team_id = ? "
                + "AND routine_day >= ? AND routine_day <= ? AND kind IN (" + OnCallRoutineStore.marks(TRAIL_DAY_EVENT_KINDS.size())
                + ") ORDER BY routine_day, id LIMIT ?", (rs, i) -> new TrailEvent(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5)), args.toArray());
    }

    /** Gün notu satırı (denetim izi). */
    public record TrailDayNote(String day, String note, String noteBy, String noteAt) { }

    /** Aralığın gün notları (en çok {@code limit}; {@code uk_ord_team_day}). */
    public List<TrailDayNote> trailDayNotes(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT routine_day, note, note_by_name, note_at FROM oncall_routine_days WHERE team_id = ? "
                + "AND routine_day >= ? AND routine_day <= ? AND note IS NOT NULL ORDER BY routine_day LIMIT ?",
                (rs, i) -> new TrailDayNote(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                teamId, from, to, limit);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Rapor ayarları
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record SettingRow(Long teamId, boolean monthlyReport, String updatedByName, String updatedAt) { }

    public SettingRow setting(Long teamId) {
        List<SettingRow> l = jdbc.query("SELECT team_id, monthly_report, updated_by_name, updated_at FROM "
                + "oncall_routine_report_settings WHERE team_id = ?", (rs, i) -> new SettingRow(OnCallRoutineStore.lng(rs, "team_id"),
                rs.getBoolean("monthly_report"), rs.getString("updated_by_name"), rs.getString("updated_at")), teamId);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Ayarı yazar (yoksa ekler). Döner: yazılan satır sayısı. */
    public int saveSetting(Long teamId, boolean monthly, String byName, String at) {
        int n = jdbc.update("UPDATE oncall_routine_report_settings SET monthly_report = ?, updated_by_name = ?, updated_at = ? "
                + "WHERE team_id = ?", monthly, OnCallRoutineStore.fit(byName, 200), at, teamId);
        if (n > 0) return n;
        try {
            n = jdbc.update("INSERT INTO oncall_routine_report_settings (team_id, monthly_report, updated_by_name, updated_at) "
                    + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING", teamId, monthly, OnCallRoutineStore.fit(byName, 200), at);
        } catch (DataIntegrityViolationException e) {
            n = 0;
        }
        if (n > 0) return n;
        // Eşzamanlı ekleme kazandı — değeri yine bizimki olsun
        return jdbc.update("UPDATE oncall_routine_report_settings SET monthly_report = ?, updated_by_name = ?, updated_at = ? "
                + "WHERE team_id = ?", monthly, OnCallRoutineStore.fit(byName, 200), at, teamId);
    }

    /** Aylık raporu açık takımlar (en çok {@code limit}). */
    public List<Long> monthlyEnabledTeams(int limit) {
        return monthlyEnabledTeams(null, limit);
    }

    /** Aylık raporu açık takımlar — kimlik anahtarı sayfası ({@code team_id > after}; null = baştan). */
    public List<Long> monthlyEnabledTeams(Long after, int limit) {
        return jdbc.query("SELECT team_id FROM oncall_routine_report_settings WHERE monthly_report = TRUE AND team_id > ? "
                        + "ORDER BY team_id LIMIT ?",
                (rs, i) -> OnCallRoutineStore.lng(rs, "team_id"), after == null ? Long.MIN_VALUE : after, limit);
    }

    public boolean anyMonthlyEnabled() {
        List<Integer> l = jdbc.query("SELECT 1 FROM oncall_routine_report_settings WHERE monthly_report = TRUE LIMIT 1",
                (rs, i) -> 1);
        return !l.isEmpty();
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Aylık rapor gönderim kayıtları (sahiplenme)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record MonthlyRow(Long id, Long teamId, String month, String status, String reason, String recipientSource,
                             String recipients, String mailStatus, Double onTimePct, String claimedAt, String finishedAt,
                             String createdAt, Integer attempts, String mailSubject) {
        /** Deneme sayısı (NULL = eski satır = 1). */
        public int attemptCount() {
            return attempts == null || attempts < 1 ? 1 : attempts;
        }
    }

    private static final String MONTHLY_COLS = "id, team_id, report_month, status, reason, recipient_source, recipients, "
            + "mail_status, on_time_pct, claimed_at, finished_at, created_at, attempts, mail_subject";

    private static final RowMapper<MonthlyRow> MONTHLY = (rs, i) -> new MonthlyRow(OnCallRoutineStore.lng(rs, "id"),
            OnCallRoutineStore.lng(rs, "team_id"), rs.getString("report_month"), rs.getString("status"), rs.getString("reason"),
            rs.getString("recipient_source"), rs.getString("recipients"), rs.getString("mail_status"), dbl(rs, "on_time_pct"),
            rs.getString("claimed_at"), rs.getString("finished_at"), rs.getString("created_at"),
            OnCallRoutineStore.intOrNull(rs, "attempts"), rs.getString("mail_subject"));

    /** Takımların bu ay için var olan satırları (takım → satır). */
    public Map<Long, MonthlyRow> monthlyRows(Collection<Long> teamIds, String month) {
        Map<Long, MonthlyRow> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        List<Object> args = new ArrayList<>(teamIds);
        args.add(month);
        for (MonthlyRow r : jdbc.query("SELECT " + MONTHLY_COLS + " FROM oncall_routine_monthly_reports WHERE team_id IN ("
                + OnCallRoutineStore.marks(teamIds.size()) + ") AND report_month = ?", MONTHLY, args.toArray())) {
            out.put(r.teamId(), r);
        }
        return out;
    }

    /** Takımın son gönderim kaydı (ekran için). */
    public MonthlyRow latestMonthly(Long teamId) {
        List<MonthlyRow> l = jdbc.query("SELECT " + MONTHLY_COLS + " FROM oncall_routine_monthly_reports WHERE team_id = ? "
                + "ORDER BY report_month DESC, id DESC LIMIT 1", MONTHLY, teamId);
        return l.isEmpty() ? null : l.get(0);
    }

    /**
     * Sahiplenme: satırı ekleyen kazanır (takım × ay benzersiz). {@code status} SENDING ya da doğrudan son durum (karar
     * satırı). Kazanılırsa kimlik, kaybedilirse null.
     */
    public Long claimMonthly(Long teamId, String month, String status, String reason, String at, String by) {
        return claimMonthly(teamId, month, status, reason, at, by, null);
    }

    /** {@link #claimMonthly} + sahiplenme anındaki posta konusu (bayat satır izden kapatılırken bu konuyla aranır). */
    public Long claimMonthly(Long teamId, String month, String status, String reason, String at, String by, String subject) {
        int n;
        try {
            n = jdbc.update("INSERT INTO oncall_routine_monthly_reports (team_id, report_month, status, reason, claimed_at, "
                    + "claimed_by, finished_at, created_at, attempts, mail_subject) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?) "
                    + "ON CONFLICT DO NOTHING",
                    teamId, month, status, reason, at, OnCallRoutineStore.fit(by, 120),
                    OnCallRoutineReportCodes.MONTHLY_STATUSES.get(0).equals(status) ? null : at, at,
                    com.sitemonitor.model.NotificationLog.fit(subject, 255));
        } catch (DataIntegrityViolationException e) {
            return null;
        }
        if (n != 1) return null;
        MonthlyRow r = monthlyRows(List.of(teamId), month).get(teamId);
        return r == null ? null : r.id();
    }

    /** Sonuç yazımı — yalnız bu sahiplenmenin SENDING satırına (koşullu). */
    public int finishMonthly(Long id, String claimedAt, String status, String reason, String recipientSource, String recipients,
                             String mailStatus, Double onTimePct, String at) {
        return jdbc.update("UPDATE oncall_routine_monthly_reports SET status = ?, reason = ?, recipient_source = ?, "
                + "recipients = ?, mail_status = ?, on_time_pct = ?, finished_at = ? WHERE id = ? AND status = 'SENDING' "
                + "AND claimed_at = ?", status, reason, recipientSource, OnCallRoutineStore.fit(recipients, 1000),
                OnCallRoutineStore.fit(mailStatus, 255), onTimePct, at, id, claimedAt);
    }

    /** Ölü pod: süresi geçmiş SENDING satırları (en çok {@code limit}). */
    public List<MonthlyRow> staleMonthly(String before, int limit) {
        return jdbc.query("SELECT " + MONTHLY_COLS + " FROM oncall_routine_monthly_reports WHERE status = 'SENDING' "
                + "AND claimed_at < ? ORDER BY id LIMIT ?", MONTHLY, before, limit);
    }

    /**
     * Yeniden denenebilir satırlar (2026-12-11 inceleme #3): bu ayın geçici hatayla ({@code reason = 'ERROR'}) FAILED kalan,
     * deneme sayısı sınırın altında ve son denemesi {@code finishedBefore}'dan eski satırları.
     */
    public List<MonthlyRow> retryableMonthly(String month, String finishedBefore, int maxAttempts, int limit) {
        return jdbc.query("SELECT " + MONTHLY_COLS + " FROM oncall_routine_monthly_reports WHERE report_month = ? "
                + "AND status = 'FAILED' AND reason = 'ERROR' AND COALESCE(attempts, 1) < ? AND finished_at <= ? "
                + "ORDER BY id LIMIT ?", MONTHLY, month, maxAttempts, finishedBefore, limit);
    }

    /**
     * Koşullu yeniden sahiplenme: yalnız okunan FAILED durumu ve deneme sayısı yerindeyse SENDING + deneme +1 (iki pod →
     * tek kazanan). Kazanılırsa 1.
     */
    public int reclaimMonthly(Long id, int seenAttempts, String seenFinishedAt, String at, String by) {
        return reclaimMonthly(id, seenAttempts, seenFinishedAt, at, by, null);
    }

    /** {@link #reclaimMonthly} + bu denemenin posta konusu (null = önceki konu korunur). */
    public int reclaimMonthly(Long id, int seenAttempts, String seenFinishedAt, String at, String by, String subject) {
        return jdbc.update("UPDATE oncall_routine_monthly_reports SET status = 'SENDING', reason = NULL, claimed_at = ?, "
                + "claimed_by = ?, finished_at = NULL, attempts = ?, mail_subject = COALESCE(?, mail_subject) WHERE id = ? "
                + "AND status = 'FAILED' AND COALESCE(attempts, 1) = ? AND finished_at = ?", at, OnCallRoutineStore.fit(by, 120),
                seenAttempts + 1, com.sitemonitor.model.NotificationLog.fit(subject, 255), id, seenAttempts, seenFinishedAt);
    }

    /** Bayat SENDING satırını izin yazdığı son durumla kapatır (yalnız hâlâ bu sahiplenmenin SENDING'i ise). */
    public int settleMonthlyFromTrace(Long id, String claimedAt, String status, String reason, String mailStatus, String at) {
        return jdbc.update("UPDATE oncall_routine_monthly_reports SET status = ?, reason = ?, mail_status = ?, finished_at = ? "
                + "WHERE id = ? AND status = 'SENDING' AND claimed_at = ?", status, reason,
                OnCallRoutineStore.fit(mailStatus, 255), at, id, claimedAt);
    }

    public int markMonthlyUnknown(Long id, String claimedAt, String at) {
        return jdbc.update("UPDATE oncall_routine_monthly_reports SET status = 'UNKNOWN', reason = 'INTERRUPTED', finished_at = ? "
                + "WHERE id = ? AND status = 'SENDING' AND claimed_at = ?", at, id, claimedAt);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Denetim izi rapor kaydı
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record AuditRow(Long id, String uid, Long teamId, String teamName, String fromDay, String toDay, Long createdById,
                           String createdByName, String createdAt, String dataSha256, String fileSha256, Long sizeBytes,
                           Integer rowCount) { }

    private static final String AUDIT_COLS = "id, report_uid, team_id, team_name, from_day, to_day, created_by_id, "
            + "created_by_name, created_at, data_sha256, file_sha256, size_bytes, row_count";

    private static final RowMapper<AuditRow> AUDIT = (rs, i) -> new AuditRow(OnCallRoutineStore.lng(rs, "id"),
            rs.getString("report_uid"), OnCallRoutineStore.lng(rs, "team_id"), rs.getString("team_name"), rs.getString("from_day"),
            rs.getString("to_day"), OnCallRoutineStore.lng(rs, "created_by_id"), rs.getString("created_by_name"),
            rs.getString("created_at"), rs.getString("data_sha256"), rs.getString("file_sha256"),
            OnCallRoutineStore.lng(rs, "size_bytes"), OnCallRoutineStore.intOrNull(rs, "row_count"));

    public void insertAudit(AuditRow r) {
        jdbc.update("INSERT INTO oncall_routine_audit_reports (report_uid, team_id, team_name, from_day, to_day, created_by_id, "
                + "created_by_name, created_at, data_sha256, file_sha256, size_bytes, row_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, "
                + "?, ?, ?)", r.uid(), r.teamId(), OnCallRoutineStore.fit(r.teamName(), 255), r.fromDay(), r.toDay(),
                r.createdById(), OnCallRoutineStore.fit(r.createdByName(), 200), r.createdAt(), r.dataSha256(), r.fileSha256(),
                r.sizeBytes(), r.rowCount());
    }

    public AuditRow auditByFile(String sha) {
        List<AuditRow> l = jdbc.query("SELECT " + AUDIT_COLS + " FROM oncall_routine_audit_reports WHERE file_sha256 = ? "
                + "ORDER BY id LIMIT 1", AUDIT, sha);
        return l.isEmpty() ? null : l.get(0);
    }

    public AuditRow auditByData(String sha) {
        List<AuditRow> l = jdbc.query("SELECT " + AUDIT_COLS + " FROM oncall_routine_audit_reports WHERE data_sha256 = ? "
                + "ORDER BY id LIMIT 1", AUDIT, sha);
        return l.isEmpty() ? null : l.get(0);
    }

    public AuditRow auditByUid(String uid) {
        List<AuditRow> l = jdbc.query("SELECT " + AUDIT_COLS + " FROM oncall_routine_audit_reports WHERE report_uid = ?",
                AUDIT, uid);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<AuditRow> auditsOfTeam(Long teamId, int limit) {
        return jdbc.query("SELECT " + AUDIT_COLS + " FROM oncall_routine_audit_reports WHERE team_id = ? "
                + "ORDER BY created_at DESC, id DESC LIMIT ?", AUDIT, teamId, limit);
    }

    static Double dbl(ResultSet rs, String col) throws SQLException {
        Object o = rs.getObject(col);
        return o instanceof Number n ? Double.valueOf(n.doubleValue()) : null;
    }
}
