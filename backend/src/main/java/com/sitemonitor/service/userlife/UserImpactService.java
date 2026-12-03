package com.sitemonitor.service.userlife;

import com.sitemonitor.service.EscalationContactScope;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.userlife.UserLifecycleQueries.ContactRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * Ayrılış (offboarding) etki analizi (Y2 §5, 2026-12-03): bir kişi — ya da toplu pasife almada bir KÜME kişi — gidince
 * neyi tek başına taşıyordu? Salt okur, hiçbir şey değiştirmez; pasife alma / silme akışı aynı kalır (uyarır, bloklamaz).
 *
 * <p><b>Küme kuralı:</b> "tek kişi" hesapları KÜMEYE göredir — iki kişi birlikte pasife alınıyorsa, o seviyedeki iki kişiden
 * hiçbiri tek tek "tek" değildir ama ikisi birlikte seviyeyi boşaltır; bu yüzden kalan alıcılar kümenin TAMAMI çıkarılarak
 * hesaplanır. Bir adres kümedeki kişilerin dışında ETKİN bir hesaba da aitse gitmez (ortak kutu).
 *
 * <p><b>Maliyet:</b> SABİT sayıda sorgu (≈ 24), kişi sayısından bağımsız ({@code IN} listeleri 500'lük parçalar). Her bölüm
 * kendi {@code try}'ında okunur; okunamayan bölüm {@code unreadable} listesine yazılır — "yok" değil, "okunamadı".
 *
 * <p><b>Ciddiyet:</b> {@code critical} (kırmızı: o seviyede / çizelgede / listede tek kişi, şu an nöbetçi, son onaylayıcı,
 * tek teslim edilebilir adres), {@code warning} (rol / sorumluluk el değiştirmeli), {@code info} (bilgi: paylaşımlar,
 * pasif kayıtlar). Kategori ve ciddiyet kodları KALICI — arayüz metni {@code uimp.cat.<CODE>}.
 */
@Slf4j
@Service
public class UserImpactService {

    public static final String SEV_CRITICAL = "critical";
    public static final String SEV_WARNING = "warning";
    public static final String SEV_INFO = "info";

    /** Kategori kodları (kalıcı; sıra = arayüzdeki sıra). */
    public static final List<String> CATEGORIES = List.of(
            "TEAM_LEADER", "TEAM_MANAGER", "ESCALATION_CONTACT", "ONCALL_MEMBER", "ONCALL_OVERRIDE", "NOC_CALL_LIST",
            "NOTIFICATION_GROUP", "TEAM_ADDRESS", "EXEC_SUMMARY", "PO_APPROVER", "INCIDENT_ACTIONS", "ALERT_FORWARD",
            "GRANT_RECEIVED", "GRANT_GIVEN", "ROUTINE_ASSIGNMENT");

    /** Okunabilir bölüm kodları ({@code unreadable} değerleri, kalıcı). */
    public static final List<String> SECTIONS = List.of(
            "teams", "escalation", "oncall", "noc", "groups", "exec_summary", "po_approver", "incident_actions",
            "alert_forwards", "grants", "routine");

    /** Bir kişide en çok kaç olay aksiyonu ayrıntısı dönülür (sayım her zaman tam). */
    static final int MAX_ACTION_ITEMS = 10;
    /** Kişi başı en çok kalem (taşma {@code truncated}). */
    static final int MAX_ITEMS_PER_USER = 300;

    static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    static final List<String> LEVELS = List.of("WARNING", "HIGH", "CRITICAL");

    private final UserLifecycleQueries q;

    @Autowired(required = false) @Lazy private OnCallService onCall;
    @Autowired(required = false) @Lazy private TechErrorApprovalService approvals;
    @Autowired(required = false) @Lazy private InactiveRecipientGuard inactiveGuard;

    private Clock clock = Clock.systemUTC();

    public UserImpactService(UserLifecycleQueries q) {
        this.q = q;
    }

    void setClock(Clock c) { this.clock = c; }
    void setOnCall(OnCallService s) { this.onCall = s; }
    void setApprovals(TechErrorApprovalService s) { this.approvals = s; }
    void setInactiveGuard(InactiveRecipientGuard g) { this.inactiveGuard = g; }

    /** Bir kalem: kategori, ciddiyet, takım (yoksa null) ve kategoriye özgü alanlar. */
    public record Item(String category, String severity, Long teamId, Map<String, Object> fields) { }

    /** Kişi başı sonuç. */
    public record UserImpact(UserRow user, List<Item> items) {
        public int count(String severity) {
            int n = 0;
            for (Item i : items) if (severity.equals(i.severity())) n++;
            return n;
        }
    }

    /** Analiz: kişi başı kalemler + okunamayan bölümler + takım adları. */
    public record Analysis(Map<Long, UserImpact> byUser, List<String> unreadable, Map<Long, String> teamNames,
                           String generatedAt) { }

    /**
     * Kümeyi analiz eder. Temel okumalar (kullanıcılar, üyelikler, takımlar) düşerse istisna fırlar (çağıran 503 döner);
     * diğer bölümler kendi {@code try}'ındadır.
     */
    public Analysis analyze(Collection<Long> rawIds) {
        Set<Long> ids = new LinkedHashSet<>();
        if (rawIds != null) for (Long id : rawIds) if (id != null) ids.add(id);
        Instant now = clock.instant();
        String nowIso = ISO.format(now);
        Map<Long, UserImpact> out = new LinkedHashMap<>();
        List<String> unreadable = new ArrayList<>();
        if (ids.isEmpty()) return new Analysis(out, unreadable, Map.of(), nowIso);

        List<UserRow> users = q.users(ids);
        Map<Long, UserRow> userById = new LinkedHashMap<>();
        for (UserRow u : users) userById.put(u.id(), u);
        Map<Long, Set<Long>> teamsOf = new HashMap<>();
        for (UserRow u : users) {
            Set<Long> s = new LinkedHashSet<>();
            if (u.teamId() != null) s.add(u.teamId());
            teamsOf.put(u.id(), s);
        }
        for (long[] m : q.memberships(userById.keySet())) teamsOf.computeIfAbsent(m[0], k -> new LinkedHashSet<>()).add(m[1]);
        Map<Long, TeamRow> teams = new HashMap<>();
        Map<Long, String> teamNames = new HashMap<>();
        for (TeamRow t : q.teams()) {
            teams.put(t.id(), t);
            teamNames.put(t.id(), t.name());
        }
        for (UserRow u : users) out.put(u.id(), new UserImpact(u, new ArrayList<>()));
        Set<Long> set = userById.keySet();

        // Kümedeki kişilerin adresleri; "giden" adres = kümenin DIŞINDA etkin sahibi olmayan.
        Map<Long, String> emailOf = new HashMap<>();
        Set<String> emails = new LinkedHashSet<>();
        for (UserRow u : users) {
            String e = normEmail(u.email());
            if (e != null) { emailOf.put(u.id(), e); emails.add(e); }
        }
        Set<String> goneEmails = new HashSet<>();
        boolean emailsKnown = true;
        try {
            Map<String, Set<Long>> owners = q.activeOwnersOfEmails(emails);
            for (String e : emails) {
                Set<Long> o = new HashSet<>(owners.getOrDefault(e, Set.of()));
                o.removeAll(set);
                if (o.isEmpty()) goneEmails.add(e);
            }
        } catch (RuntimeException e) {
            emailsKnown = false;
            log.warn("Etki analizi: adres sahipleri okunamadı: {}", e.toString());
        }

        // ── Takım liderliği / müdürlüğü ─────────────────────────────────────────────────
        for (TeamRow t : teams.values()) {
            if (t.leaderId() != null && set.contains(t.leaderId())) {
                add(out, t.leaderId(), "TEAM_LEADER", SEV_WARNING, t.id(), Map.of("team_active", t.active()));
            }
            if (t.managerId() != null && set.contains(t.managerId())) {
                add(out, t.managerId(), "TEAM_MANAGER", SEV_WARNING, t.id(), Map.of("team_active", t.active()));
            }
        }

        // ── Eskalasyon kişileri ─────────────────────────────────────────────────────────
        if (!emailsKnown) unreadable.add("escalation");
        else try {
            escalation(out, set, emailOf, goneEmails);
        } catch (RuntimeException e) {
            unreadable.add("escalation");
            log.warn("Etki analizi: eskalasyon kişileri okunamadı: {}", e.toString());
        }

        // ── Nöbet ─────────────────────────────────────────────────────────────────────
        try {
            oncall(out, set, now, nowIso);
        } catch (RuntimeException e) {
            unreadable.add("oncall");
            log.warn("Etki analizi: nöbet okunamadı: {}", e.toString());
        }

        // ── 7/24 arama listesi ───────────────────────────────────────────────────────────
        try {
            noc(out, set);
        } catch (RuntimeException e) {
            unreadable.add("noc");
            log.warn("Etki analizi: 7/24 arama listesi okunamadı: {}", e.toString());
        }

        // ── Bildirim grupları + takım adresi ─────────────────────────────────────────────
        if (!emailsKnown) unreadable.add("groups");
        else try {
            groups(out, emailOf, goneEmails, teams);
        } catch (RuntimeException e) {
            unreadable.add("groups");
            log.warn("Etki analizi: bildirim grupları okunamadı: {}", e.toString());
        }

        // ── Yönetici özeti ─────────────────────────────────────────────────────────────
        try {
            execSummary(out, set, teams);
        } catch (RuntimeException e) {
            unreadable.add("exec_summary");
            log.warn("Etki analizi: yönetici özeti ayarları okunamadı: {}", e.toString());
        }

        // ── Kanal raporu PO onaylayıcısı ────────────────────────────────────────────────
        try {
            poApprover(out, users, teamsOf, set);
        } catch (RuntimeException e) {
            unreadable.add("po_approver");
            log.warn("Etki analizi: PO onaylayıcıları okunamadı: {}", e.toString());
        }

        // ── Olay aksiyonları ────────────────────────────────────────────────────────────
        try {
            actions(out, set, now);
        } catch (RuntimeException e) {
            unreadable.add("incident_actions");
            log.warn("Etki analizi: olay aksiyonları okunamadı: {}", e.toString());
        }

        // ── Alarm iletimleri ────────────────────────────────────────────────────────────
        try {
            forwards(out, set, nowIso);
        } catch (RuntimeException e) {
            unreadable.add("alert_forwards");
            log.warn("Etki analizi: alarm iletimleri okunamadı: {}", e.toString());
        }

        // ── Erişim paylaşımları ─────────────────────────────────────────────────────────
        try {
            grants(out, users, nowIso);
        } catch (RuntimeException e) {
            unreadable.add("grants");
            log.warn("Etki analizi: erişim paylaşımları okunamadı: {}", e.toString());
        }

        // ── Nöbet rutini devralmaları ───────────────────────────────────────────────────
        try {
            routine(out, set, now);
        } catch (RuntimeException e) {
            unreadable.add("routine");
            log.warn("Etki analizi: nöbet rutini devralmaları okunamadı: {}", e.toString());
        }

        for (UserImpact ui : out.values()) {
            ui.items().sort((a, b) -> {
                int s = Integer.compare(sevRank(a.severity()), sevRank(b.severity()));
                if (s != 0) return s;
                return Integer.compare(CATEGORIES.indexOf(a.category()), CATEGORIES.indexOf(b.category()));
            });
        }
        return new Analysis(out, List.copyOf(unreadable), teamNames, nowIso);
    }

    // ── Bölümler ────────────────────────────────────────────────────────────────────────

    private void escalation(Map<Long, UserImpact> out, Set<Long> set, Map<Long, String> emailOf, Set<String> goneEmails) {
        Map<String, Long> ownerOfEmail = new HashMap<>();
        for (Map.Entry<Long, String> e : emailOf.entrySet()) if (goneEmails.contains(e.getValue())) ownerOfEmail.putIfAbsent(e.getValue(), e.getKey());
        List<ContactRow> mine = new ArrayList<>();
        for (ContactRow c : q.contactsOf(set, ownerOfEmail.keySet())) {
            boolean byUser = c.userId() != null && set.contains(c.userId());
            boolean byEmail = !byUser && c.email() != null && goneEmails.contains(normEmail(c.email()));
            // Kişi başka (kümede olmayan) bir kullanıcıya bağlıysa adres eşleşmesi onu etkilemez
            if (!byUser && (!byEmail || (c.userId() != null && !set.contains(c.userId())))) continue;
            mine.add(c);
        }
        if (mine.isEmpty()) return;
        Set<Long> teamIds = new LinkedHashSet<>();
        for (ContactRow c : mine) if (c.teamId() != null) teamIds.add(c.teamId());
        List<ContactRow> all = q.contactsOfTeams(teamIds);
        Set<Long> linked = new LinkedHashSet<>();
        for (ContactRow c : all) if (c.userId() != null) linked.add(c.userId());
        Map<Long, Boolean> active = q.activeFlags(linked);
        Map<Long, List<ContactRow>> byTeam = new HashMap<>();
        for (ContactRow c : all) if (c.teamId() != null) byTeam.computeIfAbsent(c.teamId(), k -> new ArrayList<>()).add(c);
        for (ContactRow c : mine) {
            Long owner = c.userId() != null && set.contains(c.userId()) ? c.userId() : ownerOfEmail.get(normEmail(c.email()));
            if (owner == null || !out.containsKey(owner)) continue;
            List<String> sole = new ArrayList<>();
            if (c.active() && c.teamId() != null) {
                for (String lvl : LEVELS) {
                    if (!matches(c, lvl)) continue;
                    boolean remaining = false;
                    for (ContactRow o : byTeam.getOrDefault(c.teamId(), List.of())) {
                        if (o.id() == c.id() || !matches(o, lvl)) continue;
                        if (o.userId() != null && (set.contains(o.userId()) || !Boolean.TRUE.equals(active.get(o.userId())))) continue;
                        String oe = normEmail(o.email());
                        if (o.userId() == null && oe != null && (goneEmails.contains(oe) || inactiveOnly(oe))) continue;
                        remaining = true;
                        break;
                    }
                    if (!remaining) sole.add(lvl);
                }
            }
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("contact_id", c.id());
            f.put("contact_name", c.name());
            f.put("level", c.minAlertLevel());
            f.put("contact_active", c.active());
            f.put("via", c.userId() != null && set.contains(c.userId()) ? "user" : "email");
            f.put("sole_levels", sole);
            add(out, owner, "ESCALATION_CONTACT", !c.active() ? SEV_INFO : sole.isEmpty() ? SEV_WARNING : SEV_CRITICAL,
                    c.teamId(), f);
        }
    }

    private void oncall(Map<Long, UserImpact> out, Set<Long> set, Instant now, String nowIso) {
        List<UserLifecycleQueries.ScheduleRow> schedules = q.schedules();
        Map<Long, List<Long>> membersOf = new HashMap<>();
        Set<Long> allMembers = new LinkedHashSet<>();
        Set<Long> enabledTeams = new LinkedHashSet<>();
        for (UserLifecycleQueries.ScheduleRow s : schedules) {
            List<Long> m = UserLifecycleQueries.parseIds(s.memberIds());
            membersOf.put(s.teamId(), m);
            boolean hit = false;
            for (Long id : m) if (set.contains(id)) { hit = true; break; }
            if (hit) {
                allMembers.addAll(m);
                if (s.enabled()) enabledTeams.add(s.teamId());
            }
        }
        List<UserLifecycleQueries.OverrideRow> ovr = q.futureOverrides(set, nowIso);
        for (UserLifecycleQueries.OverrideRow o : ovr) {
            for (UserLifecycleQueries.ScheduleRow s : schedules) if (s.teamId() == o.teamId() && s.enabled()) enabledTeams.add(s.teamId());
        }
        Map<Long, Boolean> active = q.activeFlags(allMembers);
        Map<Long, OnCallService.OnCallPerson> current = Map.of();
        if (onCall != null && !enabledTeams.isEmpty()) current = onCall.currentFor(enabledTeams);
        for (UserLifecycleQueries.ScheduleRow s : schedules) {
            List<Long> m = membersOf.getOrDefault(s.teamId(), List.of());
            int remaining = 0;
            for (Long id : m) if (!set.contains(id) && Boolean.TRUE.equals(active.get(id))) remaining++;
            OnCallService.OnCallPerson cur = current.get(s.teamId());
            for (Long id : m) {
                if (!set.contains(id) || !out.containsKey(id)) continue;
                boolean nowOn = s.enabled() && cur != null && id.equals(cur.userId());
                boolean sole = s.enabled() && remaining == 0;
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("enabled", s.enabled());
                f.put("on_call_now", nowOn);
                f.put("on_call_until", nowOn ? cur.until() : null);
                f.put("sole_member", sole);
                f.put("members", m.size());
                f.put("remaining_active", remaining);
                add(out, id, "ONCALL_MEMBER", !s.enabled() ? SEV_INFO : (nowOn || sole) ? SEV_CRITICAL : SEV_WARNING,
                        s.teamId(), f);
            }
        }
        for (UserLifecycleQueries.OverrideRow o : ovr) {
            if (!out.containsKey(o.userId())) continue;
            boolean activeNow = o.startsAt() != null && o.startsAt().compareTo(nowIso) <= 0;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("starts_at", o.startsAt());
            f.put("ends_at", o.endsAt());
            f.put("active_now", activeNow);
            add(out, o.userId(), "ONCALL_OVERRIDE", activeNow ? SEV_CRITICAL : SEV_WARNING, o.teamId(), f);
        }
    }

    private void noc(Map<Long, UserImpact> out, Set<Long> set) {
        List<UserLifecycleQueries.NocRow> mine = q.nocEntriesOf(set);
        if (mine.isEmpty()) return;
        Set<Long> teamIds = new LinkedHashSet<>();
        for (UserLifecycleQueries.NocRow r : mine) teamIds.add(r.teamId());
        List<UserLifecycleQueries.NocRow> all = q.nocEntriesOfTeams(teamIds);
        Set<Long> people = new LinkedHashSet<>();
        for (UserLifecycleQueries.NocRow r : all) people.add(r.userId());
        Map<Long, Boolean> active = q.activeFlags(people);
        Map<Long, int[]> perTeam = new HashMap<>();   // [total, remaining]
        for (UserLifecycleQueries.NocRow r : all) {
            int[] c = perTeam.computeIfAbsent(r.teamId(), k -> new int[2]);
            c[0]++;
            if (!set.contains(r.userId()) && Boolean.TRUE.equals(active.get(r.userId()))) c[1]++;
        }
        for (UserLifecycleQueries.NocRow r : mine) {
            if (!out.containsKey(r.userId())) continue;
            int[] c = perTeam.getOrDefault(r.teamId(), new int[2]);
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("position", r.position());
            f.put("total", c[0]);
            f.put("remaining_active", c[1]);
            f.put("sole", c[1] == 0);
            add(out, r.userId(), "NOC_CALL_LIST", c[1] == 0 ? SEV_CRITICAL : SEV_WARNING, r.teamId(), f);
        }
    }

    private void groups(Map<Long, UserImpact> out, Map<Long, String> emailOf, Set<String> goneEmails, Map<Long, TeamRow> teams) {
        if (emailOf.isEmpty()) return;
        Map<String, List<Long>> usersOfEmail = new HashMap<>();
        for (Map.Entry<Long, String> e : emailOf.entrySet()) usersOfEmail.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        for (UserLifecycleQueries.GroupRow g : q.activeGroups()) {
            List<String> list = UserLifecycleQueries.parseEmails(g.emails());
            List<Long> hit = new ArrayList<>();
            for (String e : list) for (Long u : usersOfEmail.getOrDefault(e, List.of())) if (!hit.contains(u)) hit.add(u);
            if (hit.isEmpty()) continue;
            int remaining = deliverable(list, goneEmails);
            for (Long u : hit) {
                if (!goneEmails.contains(emailOf.get(u))) continue;   // adres başka etkin hesapta kalıyor → etkilenmez
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("group_id", g.id());
                f.put("group_name", g.name());
                f.put("is_default", g.isDefault());
                f.put("addresses", list.size());
                f.put("remaining_deliverable", remaining);
                f.put("sole", remaining == 0);
                add(out, u, "NOTIFICATION_GROUP", remaining == 0 ? SEV_CRITICAL : SEV_WARNING, g.teamId(), f);
            }
        }
        for (TeamRow t : teams.values()) {
            List<String> list = UserLifecycleQueries.parseEmails(t.email());
            if (list.isEmpty()) continue;
            int remaining = deliverable(list, goneEmails);
            for (String e : list) {
                for (Long u : usersOfEmail.getOrDefault(e, List.of())) {
                    if (!goneEmails.contains(e)) continue;
                    Map<String, Object> f = new LinkedHashMap<>();
                    f.put("addresses", list.size());
                    f.put("remaining_deliverable", remaining);
                    f.put("sole", remaining == 0);
                    add(out, u, "TEAM_ADDRESS", remaining == 0 ? SEV_CRITICAL : SEV_WARNING, t.id(), f);
                }
            }
        }
    }

    private int deliverable(List<String> list, Set<String> goneEmails) {
        int n = 0;
        for (String e : list) if (!goneEmails.contains(e) && !inactiveOnly(e)) n++;
        return n;
    }

    private void execSummary(Map<Long, UserImpact> out, Set<Long> set, Map<Long, TeamRow> teams) {
        for (UserLifecycleQueries.ExecRow r : q.execSettings()) {
            Set<Long> hit = new LinkedHashSet<>();
            for (Long id : UserLifecycleQueries.parseIds(r.recipientUserIds())) if (set.contains(id)) hit.add(id);
            TeamRow t = teams.get(r.teamId());
            Long mgr = t == null ? null : t.managerId();
            for (Long id : hit) {
                add(out, id, "EXEC_SUMMARY", r.enabled() ? SEV_WARNING : SEV_INFO, r.teamId(),
                        Map.of("enabled", r.enabled(), "via", "selected"));
            }
            if (r.includeManager() && mgr != null && set.contains(mgr) && !hit.contains(mgr)) {
                add(out, mgr, "EXEC_SUMMARY", r.enabled() ? SEV_WARNING : SEV_INFO, r.teamId(),
                        Map.of("enabled", r.enabled(), "via", "manager"));
            }
        }
    }

    private void poApprover(Map<Long, UserImpact> out, List<UserRow> users, Map<Long, Set<Long>> teamsOf, Set<Long> set) {
        Map<Long, List<Long>> poTeams = new LinkedHashMap<>();
        Set<Long> teamIds = new LinkedHashSet<>();
        for (UserRow u : users) {
            if (!u.active() || !TechErrorApprovalService.APPROVER_ROLE.equalsIgnoreCase(u.orgRole() == null ? "" : u.orgRole().trim())) continue;
            List<Long> t = new ArrayList<>(teamsOf.getOrDefault(u.id(), Set.of()));
            if (t.isEmpty()) continue;
            poTeams.put(u.id(), t);
            teamIds.addAll(t);
        }
        if (teamIds.isEmpty()) return;
        Map<Long, Integer> flowChannels = new HashMap<>();
        for (UserLifecycleQueries.ChannelRow c : q.channelsOfTeams(teamIds)) {
            if (!c.active() || UserLifecycleQueries.parseEmails(c.executiveEmails()).isEmpty()) continue;
            flowChannels.merge(c.teamId(), 1, Integer::sum);
        }
        if (flowChannels.isEmpty()) return;
        Map<Long, Set<Long>> approvers = approvals == null ? null : approvals.approverIdsByTeam(flowChannels.keySet());
        for (Map.Entry<Long, List<Long>> e : poTeams.entrySet()) {
            for (Long t : e.getValue()) {
                Integer n = flowChannels.get(t);
                if (n == null) continue;
                Boolean last = null;
                if (approvers != null) {
                    Set<Long> a = new HashSet<>(approvers.getOrDefault(t, Set.of()));
                    if (!a.contains(e.getKey())) continue;   // kural onu onaylayıcı saymıyor (ön ek kuralı vb.)
                    a.removeAll(set);
                    last = a.isEmpty();
                }
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("channels", n);
                f.put("last_approver", last);
                add(out, e.getKey(), "PO_APPROVER", Boolean.TRUE.equals(last) ? SEV_CRITICAL : SEV_WARNING, t, f);
            }
        }
    }

    private void actions(Map<Long, UserImpact> out, Set<Long> set, Instant now) {
        String today = LocalDate.ofInstant(now, IST).toString();
        Map<Long, List<UserLifecycleQueries.ActionRow>> byOwner = new LinkedHashMap<>();
        for (UserLifecycleQueries.ActionRow a : q.openActionsOf(set)) byOwner.computeIfAbsent(a.ownerUserId(), k -> new ArrayList<>()).add(a);
        for (Map.Entry<Long, List<UserLifecycleQueries.ActionRow>> e : byOwner.entrySet()) {
            if (!out.containsKey(e.getKey())) continue;
            int overdue = 0;
            List<Map<String, Object>> items = new ArrayList<>();
            for (UserLifecycleQueries.ActionRow a : e.getValue()) {
                boolean late = a.dueDate() != null && a.dueDate().compareTo(today) < 0;
                if (late) overdue++;
                if (items.size() < MAX_ACTION_ITEMS) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("action_id", a.id());
                    m.put("incident_id", a.incidentId());
                    m.put("title", a.title());
                    m.put("due_date", a.dueDate());
                    m.put("overdue", late);
                    items.add(m);
                }
            }
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("open", e.getValue().size());
            f.put("overdue", overdue);
            f.put("actions", items);
            add(out, e.getKey(), "INCIDENT_ACTIONS", SEV_WARNING, null, f);
        }
    }

    private void forwards(Map<Long, UserImpact> out, Set<Long> set, String nowIso) {
        List<UserLifecycleQueries.ForwardRow> rows = q.memberForwards();
        Map<Long, List<Long>> members = new HashMap<>();
        Set<Long> people = new LinkedHashSet<>();
        for (UserLifecycleQueries.ForwardRow r : rows) {
            List<Long> m = UserLifecycleQueries.parseIds(r.recipientUserIds());
            members.put(r.id(), m);
            boolean hit = false;
            for (Long id : m) if (set.contains(id)) { hit = true; break; }
            if (hit) people.addAll(m);
        }
        if (people.isEmpty()) return;
        Map<Long, Boolean> active = q.activeFlags(people);
        for (UserLifecycleQueries.ForwardRow r : rows) {
            List<Long> m = members.getOrDefault(r.id(), List.of());
            int remaining = 0;
            for (Long id : m) if (!set.contains(id) && Boolean.TRUE.equals(active.get(id))) remaining++;
            boolean live = r.enabled() && (r.expiresAt() == null || r.expiresAt().compareTo(nowIso) > 0);
            for (Long id : m) {
                if (!set.contains(id) || !out.containsKey(id)) continue;
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("forward_id", r.id());
                f.put("recipient_team_id", r.recipientTeamId());
                f.put("live", live);
                f.put("remaining_members", remaining);
                f.put("sole", remaining == 0);
                add(out, id, "ALERT_FORWARD", !live ? SEV_INFO : remaining == 0 ? SEV_CRITICAL : SEV_WARNING, r.ownerTeamId(), f);
            }
        }
    }

    private void grants(Map<Long, UserImpact> out, List<UserRow> users, String nowIso) {
        for (UserLifecycleQueries.GrantRow g : q.grantsReceivedBy(out.keySet())) {
            if (g.granteeUserId() == null || !out.containsKey(g.granteeUserId())) continue;
            if (g.expiresAt() != null && g.expiresAt().compareTo(nowIso) <= 0) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("grant_id", g.id());
            f.put("level", g.level());
            f.put("expires_at", g.expiresAt());
            add(out, g.granteeUserId(), "GRANT_RECEIVED", SEV_INFO, g.ownerTeamId(), f);
        }
        Map<String, Long> byUpper = new HashMap<>();
        for (UserRow u : users) if (u.username() != null) byUpper.put(u.username().toUpperCase(Locale.ROOT), u.id());
        for (UserLifecycleQueries.GrantRow g : q.grantsGivenBy(byUpper.keySet())) {
            Long id = g.createdBy() == null ? null : byUpper.get(g.createdBy().toUpperCase(Locale.ROOT));
            if (id == null || !out.containsKey(id)) continue;
            if (g.expiresAt() != null && g.expiresAt().compareTo(nowIso) <= 0) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("grant_id", g.id());
            f.put("level", g.level());
            f.put("expires_at", g.expiresAt());
            f.put("grantee_type", g.granteeType());
            f.put("grantee_team_id", g.granteeTeamId());
            add(out, id, "GRANT_GIVEN", SEV_INFO, g.ownerTeamId(), f);
        }
    }

    private void routine(Map<Long, UserImpact> out, Set<Long> set, Instant now) {
        String since = LocalDate.ofInstant(now, IST).minusDays(6).toString();
        for (UserLifecycleQueries.AssignRow a : q.routineAssignmentsOf(set, since)) {
            if (!out.containsKey(a.userId())) continue;
            add(out, a.userId(), "ROUTINE_ASSIGNMENT", SEV_WARNING, a.teamId(), Map.of("scope", a.scope(), "scope_key", a.scopeKey()));
        }
    }

    // ── Yardımcılar ───────────────────────────────────────────────────────────────────

    private boolean inactiveOnly(String email) {
        InactiveRecipientGuard g = inactiveGuard;
        if (g == null || email == null) return false;
        try {
            return g.isInactiveOnlyEmail(email);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** {@link EscalationContactScope#matchesLevel} kuralının satır eşi (etkinlik ayrı denetlenir). */
    static boolean matches(ContactRow c, String level) {
        if (c == null || !c.active()) return false;
        String min = c.minAlertLevel() == null ? "" : c.minAlertLevel().trim().toUpperCase(Locale.ROOT);
        return switch (level) {
            case "CRITICAL" -> true;
            case "HIGH" -> "WARNING".equals(min) || "HIGH".equals(min);
            default -> "WARNING".equals(min);
        };
    }

    static String normEmail(String e) {
        if (e == null) return null;
        String t = e.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() || t.indexOf('@') <= 0 ? null : t;
    }

    static int sevRank(String s) {
        return SEV_CRITICAL.equals(s) ? 0 : SEV_WARNING.equals(s) ? 1 : 2;
    }

    private static void add(Map<Long, UserImpact> out, Long userId, String category, String severity, Long teamId,
                            Map<String, Object> fields) {
        UserImpact ui = userId == null ? null : out.get(userId);
        if (ui == null || ui.items().size() >= MAX_ITEMS_PER_USER) return;
        ui.items().add(new Item(category, severity, teamId, fields));
    }

    // ── Kablo biçimi ────────────────────────────────────────────────────────────────────

    /**
     * Tek kişinin kablo biçimi. {@code canSee(teamId)} false olan kalem ayrıntısız sayılır ({@code hidden}) — kapsamlı
     * yöneticiye başka takımın grup / kişi / paylaşım adları gösterilmez. {@code showActionTitles}: olay aksiyonu başlıkları
     * (takımsız) yalnız kurum geneli görücüye.
     */
    public static Map<String, Object> toWire(UserImpact ui, Analysis a, LongPredicate canSee, boolean showActionTitles) {
        Map<String, Object> m = new LinkedHashMap<>();
        UserRow u = ui.user();
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", com.sitemonitor.service.userref.UserRef.of(u.id()));
        user.put("username", u.username());
        user.put("display_name", u.displayName());
        user.put("active", u.active());
        user.put("auth_source", u.authSource());
        user.put("system_role", u.systemRole());
        m.put("user", user);
        List<Map<String, Object>> items = new ArrayList<>();
        int critical = 0, warning = 0, info = 0, hidden = 0;
        for (Item i : ui.items()) {
            if (i.teamId() != null && !canSee.test(i.teamId())) { hidden++; continue; }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("category", i.category());
            row.put("severity", i.severity());
            row.put("team_id", i.teamId());
            row.put("team_name", i.teamId() == null ? null : a.teamNames().get(i.teamId()));
            Map<String, Object> f = new LinkedHashMap<>(i.fields());
            if ("INCIDENT_ACTIONS".equals(i.category()) && !showActionTitles) f.remove("actions");
            if (f.get("recipient_team_id") instanceof Long rt) f.put("recipient_team_name", a.teamNames().get(rt));
            if (f.get("grantee_team_id") instanceof Long gt) f.put("grantee_team_name", a.teamNames().get(gt));
            row.putAll(f);
            items.add(row);
            switch (i.severity()) {
                case SEV_CRITICAL -> critical++;
                case SEV_WARNING -> warning++;
                default -> info++;
            }
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("critical", critical);
        counts.put("warning", warning);
        counts.put("info", info);
        counts.put("hidden", hidden);
        m.put("counts", counts);
        m.put("items", items);
        m.put("unreadable", a.unreadable());
        m.put("generated_at", a.generatedAt());
        return m;
    }

    /** Toplu önizleme özeti (kişi başı sayılar + kategori kodları; ayrıntısız) — global görücü için. */
    public static Map<String, Object> summaryOf(UserImpact ui) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("critical", ui.count(SEV_CRITICAL));
        m.put("warning", ui.count(SEV_WARNING));
        m.put("info", ui.count(SEV_INFO));
        List<String> codes = new ArrayList<>();
        for (Item i : ui.items()) {
            if (SEV_INFO.equals(i.severity())) continue;
            String code = SEV_CRITICAL.equals(i.severity()) ? i.category() + ":critical" : i.category();
            if (!codes.contains(code)) codes.add(code);
            if (codes.size() >= 6) break;
        }
        m.put("codes", codes);
        return m;
    }
}
