package com.sitemonitor.service;

import com.sitemonitor.service.incident.IncidentPostmortemService;
import com.sitemonitor.service.oncall.OnCallRotation;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.techerror.TechErrorReportSender;
import com.sitemonitor.service.techerror.TechErrorVisibilityService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bildirim kutusu "Görevlerim" (2026-12-03, D1 günlük akış): KİŞİYE düşen işler — alarm dışı, bekleyen eylemler.
 *
 * <ul>
 *   <li>{@code approval_pending}: kişi onaylayıcısı olduğu (aktif PO, takım üyesi — {@link TechErrorApprovalService} kuralı)
 *       takımın, onay bekleyen ve eskimemiş kanal teknik hata raporu (kanalın onay akışı açık, modül takıma açık).</li>
 *   <li>{@code action_overdue}: sahibi kişi olan, süresi geçmiş açık postmortem aksiyonu (olay geçmişi aksiyon listesi kuralı).</li>
 *   <li>{@code oncall_upcoming}: kişinin 24 saat içinde BAŞLAYACAK nöbeti (etkin çizelge, yer değiştirme dahil).</li>
 * </ul>
 * {@code forward_received} kurum belleğindeki açık alarmlardan {@link InboxService} içinde üretilir.
 *
 * <p>Her tür KENDİ okuma kapısıyla — izin yoksa o türün sorgusu hiç atılmaz ({@link Context} bayrakları çağıranda,
 * oturumdan). Sorgular dar ve kişiye özgü, tür başına sabit sayıda; her tür en çok {@link #MAX_PER_KIND} satır. Bir türün
 * okunamaması diğerlerini düşürmez (o tür boş).
 */
@Service
@Slf4j
public class InboxTaskService {

    static final int MAX_PER_KIND = 20;
    static final Duration ONCALL_WINDOW = Duration.ofHours(24);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Görev türleri — kalıcı adlar (istemci {@code inboxModel.TASK_KINDS} ile aynı). */
    public static final List<String> KINDS = List.of("approval_pending", "action_overdue", "oncall_upcoming", "forward_received",
            "reminder_due", "routine_assigned");

    private final JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TechErrorApprovalService approvals;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OnCallService oncall;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.reminder.ReminderService reminders;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.oncallroutine.OnCallRoutineService routines;

    public InboxTaskService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Test kancası. */
    void setApprovals(TechErrorApprovalService a) { this.approvals = a; }
    void setOncall(OnCallService o) { this.oncall = o; }
    void setReminders(com.sitemonitor.service.reminder.ReminderService r) { this.reminders = r; }
    void setRoutines(com.sitemonitor.service.oncallroutine.OnCallRoutineService r) { this.routines = r; }

    /**
     * Kişi bağlamı. {@code memberTeamIds}: kişinin üye olduğu takımlar (birincil + ek). Bayraklar oturumdaki izinlerdir:
     * {@code approvals} = {@code tech_error_reports.read/view} ∧ {@code tech_error_reports.approve/execute};
     * {@code actions} = {@code incidents.view/view}; {@code oncall} = {@code oncall.read/view}; {@code forwards} =
     * {@code alerts.read/view}. {@code canReadAlertTeam}: iletilen alarmın sahip takımı kişinin alarm okuma kapsamında mı
     * (bağlantı ancak o zaman verilir); {@code seesAllAlerts}: 7/24 konsolu / global görüntüleyici.
     */
    public record Context(Long userId, Collection<Long> memberTeamIds, boolean approvals, boolean actions, boolean oncall,
                          boolean forwards, java.util.function.Predicate<Long> canReadAlertTeam, boolean seesAllAlerts,
                          boolean reminders, boolean routines) {
        /** Hatırlatmalar öncesi biçim (2026-12-11) — hatırlatma görevi istenmez. */
        public Context(Long userId, Collection<Long> memberTeamIds, boolean approvals, boolean actions, boolean oncall,
                       boolean forwards, java.util.function.Predicate<Long> canReadAlertTeam, boolean seesAllAlerts) {
            this(userId, memberTeamIds, approvals, actions, oncall, forwards, canReadAlertTeam, seesAllAlerts, false, false);
        }

        /** Nöbet rutini atamaları öncesi biçim (2026-12-24) — atanmış rutin görevi istenmez. */
        public Context(Long userId, Collection<Long> memberTeamIds, boolean approvals, boolean actions, boolean oncall,
                       boolean forwards, java.util.function.Predicate<Long> canReadAlertTeam, boolean seesAllAlerts,
                       boolean reminders) {
            this(userId, memberTeamIds, approvals, actions, oncall, forwards, canReadAlertTeam, seesAllAlerts, reminders, false);
        }

        public Context {
            memberTeamIds = memberTeamIds == null ? List.of() : List.copyOf(new LinkedHashSet<>(
                    memberTeamIds.stream().filter(java.util.Objects::nonNull).toList()));
            canReadAlertTeam = canReadAlertTeam == null ? t -> false : canReadAlertTeam;
        }
    }

    /** Kişinin görev satırları (iletim hariç) — sıra yok (kutu sıralar). */
    public List<InboxService.Item> items(Context ctx) {
        return read(ctx).items();
    }

    /**
     * Görev satırları + OKUNAMAYAN görev türleri (2026-12-10, D1 "bilinmeyen ≠ yok"): bir tür okunamazsa satırları boş
     * kalır AMA türün kodu {@code unreadable} listesine girer — istemci "iş yok" demez, "bazı görevler okunamadı" der.
     * İzni olmayan tür hiç sorgulanmaz ve listeye de girmez.
     */
    public record Outcome(List<InboxService.Item> items, List<String> unreadable) {
        public Outcome {
            items = items == null ? List.of() : List.copyOf(items);
            unreadable = unreadable == null ? List.of() : List.copyOf(new LinkedHashSet<>(unreadable));
        }
    }

    public Outcome read(Context ctx) {
        if (ctx == null || ctx.userId() == null) return new Outcome(List.of(), List.of());
        Instant now = Instant.now();
        List<InboxService.Item> out = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        if (ctx.approvals()) out.addAll(approvalItems(ctx, failed));
        if (ctx.actions()) out.addAll(actionItems(ctx, failed));
        if (ctx.oncall()) out.addAll(oncallItems(ctx, now, failed));
        if (ctx.reminders()) out.addAll(reminderItems(ctx, now, failed));
        if (ctx.routines()) out.addAll(routineItems(ctx, failed));
        return new Outcome(out, failed);
    }

    // ── Bana atanmış nöbet rutini görevleri (N-C, 2026-12-24) ─────────────────────────────────────────

    List<InboxService.Item> routineItems(Context ctx, List<String> failed) {
        if (routines == null || ctx.memberTeamIds().isEmpty()) return List.of();
        try {
            List<InboxService.Item> out = new ArrayList<>();
            for (var r : routines.assignedTasksFor(ctx.userId(), ctx.memberTeamIds(), MAX_PER_KIND)) {
                String day = r.date().toString();
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("or_team", String.valueOf(r.teamId()));
                params.put("or_view", "today");
                // Anahtar sayıyı da taşır: atama değişince satır yeniden "okunmadı" olur
                out.add(new InboxService.Item("routine-assigned:" + r.teamId() + ":" + day + ":" + r.count(), "routine_assigned",
                        "WARNING", r.teamName(), String.valueOf(r.count()), day + "T00:00:00", "oncallroutines", params)
                        .withTeam(r.teamId(), r.teamName()));
            }
            return out;
        } catch (Exception e) {
            log.debug("inbox görevleri: atanmış rutin görevleri düştü: {}", e.toString());
            failed.add("routine_assigned");
            return List.of();
        }
    }

    // ── Onayımı bekleyen raporlar ─────────────────────────────────────────────────────────────────────

    List<InboxService.Item> approvalItems(Context ctx) { return approvalItems(ctx, new ArrayList<>()); }

    List<InboxService.Item> approvalItems(Context ctx, List<String> failed) {
        if (approvals == null || ctx.memberTeamIds().isEmpty()) return List.of();
        try {
            Map<Long, Set<Long>> byTeam = approvals.approverIdsByTeam(ctx.memberTeamIds());
            List<Long> mine = new ArrayList<>();
            for (Map.Entry<Long, Set<Long>> e : byTeam.entrySet()) {
                if (e.getValue() != null && e.getValue().contains(ctx.userId()) && moduleVisible(e.getKey())) mine.add(e.getKey());
            }
            if (mine.isEmpty()) return List.of();
            String marks = String.join(",", Collections.nCopies(mine.size(), "?"));
            List<InboxService.Item> out = new ArrayList<>();
            jdbc.query("SELECT r.id, r.channel_id, r.team_id, r.report_year, r.report_month, r.approval_requested_at,"
                    + " c.name AS channel_name, c.executive_emails, t.name AS team_name"
                    + " FROM tech_error_reports r JOIN tech_error_channels c ON c.id = r.channel_id LEFT JOIN teams t ON t.id = r.team_id"
                    + " WHERE r.team_id IN (" + marks + ") AND r.approval_state = 'PENDING'"
                    + " AND COALESCE(r.approval_rev, 0) = COALESCE(r.content_rev, 0)"
                    + " ORDER BY r.approval_requested_at DESC, r.id DESC LIMIT " + (MAX_PER_KIND * 2), rs -> {
                if (out.size() >= MAX_PER_KIND) return;
                // Onay akışı yalnız yönetici alıcısı tanımlı kanalda (approvalRequired kuralı) — alıcılar kaldırıldıysa
                // istek karar verilemez durumdadır, görev değildir.
                if (TechErrorReportSender.parseAddresses(rs.getString("executive_emails")).isEmpty()) return;
                long id = rs.getLong("id");
                long ch = rs.getLong("channel_id");
                long team = rs.getLong("team_id");
                int y = rs.getInt("report_year"), m = rs.getInt("report_month");
                String requested = rs.getString("approval_requested_at");
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("te_view", "report");
                params.put("te_ch", ch);
                params.put("te_rep", id);
                out.add(new InboxService.Item("approval:" + id + ":" + requested, "approval_pending", "WARNING",
                        rs.getString("channel_name"), String.format("%04d-%02d", y, m), requested, "channelreports", params)
                        .withTeam(team, rs.getString("team_name")));
            }, mine.toArray());
            return out;
        } catch (Exception e) {
            log.debug("inbox görevleri: onay bekleyen raporlar düştü: {}", e.toString());
            failed.add("approval_pending");
            return List.of();
        }
    }

    private static boolean moduleVisible(Long teamId) {
        try {
            return TechErrorVisibilityService.visible(teamId);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Bana düşen hatırlatmalar (2026-12-11) ───────────────────────────────────────────────────────────

    /**
     * 7 gün içinde biten ya da geciken etkin hatırlatmalar: kişisel (sahibi) ya da üyesi olduğu takımda sorumlusu kişi /
     * sorumlusuz. Seviye: geciken HIGH, bugün / yakın WARNING (bayraklı her zaman HIGH). Bağlantı hatırlatmayı açar.
     */
    List<InboxService.Item> reminderItems(Context ctx, Instant now, List<String> failed) {
        if (reminders == null) return List.of();
        try {
            List<InboxService.Item> out = new ArrayList<>();
            java.time.LocalDate today = com.sitemonitor.service.reminder.ReminderRules.today(now);
            java.time.LocalTime st = reminders.sendTime();
            for (com.sitemonitor.model.Reminder r : reminders.dueForPerson(ctx.userId(), ctx.memberTeamIds(), now, MAX_PER_KIND)) {
                java.time.LocalDate d = com.sitemonitor.service.reminder.ReminderRules.storedDate(r.getDueDate());
                if (d == null) continue;
                boolean overdue = d.isBefore(today);
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("rm_id", r.getId());
                // Bitiş anı İstanbul saatiyle hesaplanır ve Z'li yazılır (saatsiz kayıtta genel gönderim saati).
                String at = com.sitemonitor.service.reminder.ReminderRules.dueMoment(d, r.getDueTime(), st).toString();
                out.add(new InboxService.Item("reminder:" + r.getId() + ":" + r.getDueDate(), "reminder_due",
                        overdue || r.isFlagged() ? "HIGH" : "WARNING", r.getTitle(), r.getDueDate(), at, "reminders", params));
            }
            return out;
        } catch (Exception e) {
            log.debug("inbox görevleri: hatırlatmalar düştü: {}", e.toString());
            failed.add("reminder_due");
            return List.of();
        }
    }

    // ── Gecikmiş aksiyonlarım ─────────────────────────────────────────────────────────────────────────

    List<InboxService.Item> actionItems(Context ctx) { return actionItems(ctx, new ArrayList<>()); }

    List<InboxService.Item> actionItems(Context ctx, List<String> failed) {
        try {
            List<InboxService.Item> out = new ArrayList<>();
            String today = IncidentPostmortemService.today();
            jdbc.query("SELECT a.id, a.title, a.due_date, a.priority, a.incident_id, i.title AS incident_title, i.team_id, i.team_name"
                    + " FROM incident_action_items a JOIN incident_records i ON i.id = a.incident_id"
                    + " WHERE a.owner_user_id = ? AND a.status IN ('OPEN','IN_PROGRESS') AND a.due_date IS NOT NULL AND a.due_date < ?"
                    + " ORDER BY a.due_date ASC, a.id ASC LIMIT " + MAX_PER_KIND, rs -> {
                long id = rs.getLong("id");
                String due = rs.getString("due_date");
                long t = rs.getLong("team_id"); Long team = rs.wasNull() ? null : t;
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("ih_view", "actions");
                params.put("ih_amine", "1");
                params.put("ih_aover", "1");
                String priority = rs.getString("priority");
                out.add(new InboxService.Item("action:" + id + ":" + due, "action_overdue",
                        "HIGH".equalsIgnoreCase(priority) ? "HIGH" : "WARNING",
                        rs.getString("title"), rs.getString("incident_title"), due + "T00:00:00", "incident-history", params)
                        .withTeam(team, rs.getString("team_name")));
            }, ctx.userId(), today);
            return out;
        } catch (Exception e) {
            log.debug("inbox görevleri: gecikmiş aksiyonlar düştü: {}", e.toString());
            failed.add("action_overdue");
            return List.of();
        }
    }

    // ── Yaklaşan nöbetim ──────────────────────────────────────────────────────────────────────────────

    List<InboxService.Item> oncallItems(Context ctx, Instant now) { return oncallItems(ctx, now, new ArrayList<>()); }

    List<InboxService.Item> oncallItems(Context ctx, Instant now, List<String> failed) {
        if (oncall == null || ctx.memberTeamIds().isEmpty()) return List.of();
        try {
            // Okunamazsa ATAR (sessiz boş harita değil) — tür "okunamadı" olarak bildirilir
            Map<Long, List<OnCallRotation.Slot>> byTeam = oncall.upcomingSlotsChecked(ctx.memberTeamIds(), ONCALL_WINDOW);
            Instant horizon = now.plus(ONCALL_WINDOW);
            List<long[]> hits = new ArrayList<>();
            List<OnCallRotation.Slot> slots = new ArrayList<>();
            for (Map.Entry<Long, List<OnCallRotation.Slot>> e : byTeam.entrySet()) {
                OnCallRotation.Slot prev = null;
                for (OnCallRotation.Slot s : e.getValue()) {
                    boolean mine = ctx.userId().equals(s.userId());
                    // Yalnız BAŞLAYAN nöbet: şu anki dilim (başlangıç ≤ şimdi) ve aynı kişinin kesintisiz devamı görev değildir.
                    boolean continues = prev != null && ctx.userId().equals(prev.userId()) && prev.end() != null && !prev.end().isBefore(s.start());
                    if (mine && !continues && s.start() != null && s.start().isAfter(now) && !s.start().isAfter(horizon)) {
                        hits.add(new long[]{ e.getKey() });
                        slots.add(s);
                    }
                    prev = s;
                }
            }
            if (slots.isEmpty()) return List.of();
            Map<Long, String> names = teamNames(hits.stream().map(h -> h[0]).toList());
            List<InboxService.Item> out = new ArrayList<>();
            for (int i = 0; i < slots.size() && out.size() < MAX_PER_KIND; i++) {
                long team = hits.get(i)[0];
                OnCallRotation.Slot s = slots.get(i);
                String start = ISO.format(s.start());
                String end = s.end() == null ? null : ISO.format(s.end());
                // Bağlantı yok (bilgi satırı): nöbet çizelgesi takım penceresindedir; kişi o pencereyi açamayabilir.
                out.add(new InboxService.Item("oncall:" + team + ":" + start, "oncall_upcoming", "INFO",
                        names.getOrDefault(team, null), s.override() ? "override" : null, start, null, Map.of(),
                        team, names.get(team), start, end, null, null, null));
            }
            return out;
        } catch (Exception e) {
            log.debug("inbox görevleri: yaklaşan nöbet düştü: {}", e.toString());
            failed.add("oncall_upcoming");
            return List.of();
        }
    }

    private Map<Long, String> teamNames(List<Long> ids) {
        Map<Long, String> out = new HashMap<>();
        Set<Long> want = new LinkedHashSet<>(ids);
        if (want.isEmpty()) return out;
        try {
            jdbc.query("SELECT id, name FROM teams WHERE id IN (" + String.join(",", Collections.nCopies(want.size(), "?")) + ")",
                    rs -> { out.put(rs.getLong("id"), rs.getString("name")); }, want.toArray());
        } catch (Exception e) { log.debug("inbox görevleri: takım adları okunamadı: {}", e.toString()); }
        return out;
    }
}
