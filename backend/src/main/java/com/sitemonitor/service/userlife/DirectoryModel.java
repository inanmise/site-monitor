package com.sitemonitor.service.userlife;

import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kullanıcı dizininin bellek içi modeli (Y2, 2026-12-03) — DAR satırlardan ({@link UserLifecycleQueries}) kurulur, sabit
 * sorgu sayısıyla (kullanıcılar + üyelikler + takımlar). Görüş / yönetim kapsamı {@code UserService.computeViewTeamIds} /
 * {@code computeManageTeamIds} kuralının BİREBİR aynasıdır (eşdeğerlik {@code DirectoryModelTest}'te gerçek
 * {@code UserService}'e karşı sınanır); kişi başı sorgu atmaz.
 *
 * <ul>
 *   <li>yerel / bootstrap ADMIN → global ({@code null});</li>
 *   <li>AD (LDAP) ADMIN (müdür) → kendi takımları + astlarının ({@code manager_id}) takımları;</li>
 *   <li>TEAM_ADMIN → liderlik ettiği + üye olduğu takımlar;</li>
 *   <li>AUDIT → görüş global, yönetim yok; USER → görüş = üyelik, yönetim yok.</li>
 * </ul>
 */
public final class DirectoryModel {

    /** Bir takımın kişi kapsamına neden girdiği (kalıcı kodlar — arayüz metni {@code eacc.src.<code>}). */
    public static final String SRC_PRIMARY = "primary";
    public static final String SRC_MEMBER = "member";
    public static final String SRC_LEADER = "leader";
    public static final String SRC_SUBORDINATE = "subordinate";

    private final Map<Long, UserRow> users = new LinkedHashMap<>();
    private final Map<Long, TeamRow> teams = new LinkedHashMap<>();
    private final Map<Long, Set<Long>> extraTeams = new HashMap<>();
    private final Map<Long, List<Long>> subordinates = new HashMap<>();
    private final Map<Long, List<Long>> ledBy = new HashMap<>();

    public DirectoryModel(Collection<UserRow> users, Collection<long[]> memberships, Collection<TeamRow> teams) {
        if (users != null) for (UserRow u : users) this.users.put(u.id(), u);
        if (teams != null) for (TeamRow t : teams) {
            this.teams.put(t.id(), t);
            if (t.leaderId() != null) ledBy.computeIfAbsent(t.leaderId(), k -> new ArrayList<>()).add(t.id());
        }
        if (memberships != null) for (long[] m : memberships) {
            if (m == null || m.length < 2) continue;
            extraTeams.computeIfAbsent(m[0], k -> new LinkedHashSet<>()).add(m[1]);
        }
        for (UserRow u : this.users.values()) {
            if (u.managerId() != null) subordinates.computeIfAbsent(u.managerId(), k -> new ArrayList<>()).add(u.id());
        }
    }

    public static DirectoryModel load(UserLifecycleQueries q) {
        return new DirectoryModel(q.allUsers(), q.allMemberships(), q.teams());
    }

    public Collection<UserRow> users() { return users.values(); }
    public UserRow user(Long id) { return id == null ? null : users.get(id); }
    public Map<Long, TeamRow> teams() { return teams; }
    public String teamName(Long id) {
        TeamRow t = id == null ? null : teams.get(id);
        return t == null ? null : t.name();
    }

    /** Üye olunan tüm takımlar (birincil dahil), birincil önce. */
    public List<Long> memberTeams(Long userId) {
        UserRow u = users.get(userId);
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (u != null && u.teamId() != null) ids.add(u.teamId());
        ids.addAll(extraTeams.getOrDefault(userId, Set.of()));
        return new ArrayList<>(ids);
    }

    public boolean globalAdmin(UserRow u) {
        return u != null && "ADMIN".equals(u.systemRole()) && !u.ldap();
    }

    public boolean scopedAdmin(UserRow u) {
        return u != null && "ADMIN".equals(u.systemRole()) && u.ldap();
    }

    /** Görüş kapsamı: {@code null} = tüm takımlar. */
    public List<Long> viewTeams(Long userId) {
        UserRow u = users.get(userId);
        if (u == null) return List.of();
        String role = u.systemRole();
        if ("AUDIT".equals(role)) return null;
        if ("ADMIN".equals(role)) return u.ldap() ? ownPlusSubordinate(u) : null;
        if ("TEAM_ADMIN".equals(role)) return ledPlusOwn(u);
        return memberTeams(userId);
    }

    /** Yönetim kapsamı: {@code null} = tüm takımlar (global), boş = yok. */
    public List<Long> manageTeams(Long userId) {
        UserRow u = users.get(userId);
        if (u == null) return List.of();
        String role = u.systemRole();
        if ("ADMIN".equals(role)) return u.ldap() ? ownPlusSubordinate(u) : null;
        if ("TEAM_ADMIN".equals(role)) return ledPlusOwn(u);
        return List.of();
    }

    /** Takım → kapsama giriş nedenleri (görüş kapsamı için; global kişide boş). */
    public Map<Long, List<String>> viewSources(Long userId) {
        Map<Long, List<String>> out = new LinkedHashMap<>();
        UserRow u = users.get(userId);
        if (u == null) return out;
        if (u.teamId() != null) addSrc(out, u.teamId(), SRC_PRIMARY);
        for (Long t : extraTeams.getOrDefault(userId, Set.of())) if (!t.equals(u.teamId())) addSrc(out, t, SRC_MEMBER);
        String role = u.systemRole();
        if ("TEAM_ADMIN".equals(role)) for (Long t : ledBy.getOrDefault(userId, List.of())) addSrc(out, t, SRC_LEADER);
        if ("ADMIN".equals(role) && u.ldap()) {
            for (Long s : subordinates.getOrDefault(userId, List.of())) for (Long t : memberTeams(s)) addSrc(out, t, SRC_SUBORDINATE);
        }
        return out;
    }

    /** Bu takımı (global olmayan kapsamla) yöneten kişiler — müdür, TEAM_ADMIN, AD ADMIN; global yöneticiler HARİÇ. */
    public Set<Long> scopedManagersOf(Long teamId) {
        Set<Long> out = new LinkedHashSet<>();
        if (teamId == null) return out;
        for (UserRow u : users.values()) {
            List<Long> m = manageTeams(u.id());
            if (m != null && m.contains(teamId)) out.add(u.id());
        }
        return out;
    }

    private static void addSrc(Map<Long, List<String>> out, Long team, String src) {
        if (team == null) return;
        List<String> l = out.computeIfAbsent(team, k -> new ArrayList<>());
        if (!l.contains(src)) l.add(src);
    }

    private List<Long> ownPlusSubordinate(UserRow u) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(memberTeams(u.id()));
        for (Long s : subordinates.getOrDefault(u.id(), List.of())) ids.addAll(memberTeams(s));
        return new ArrayList<>(ids);
    }

    private List<Long> ledPlusOwn(UserRow u) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(ledBy.getOrDefault(u.id(), List.of()));
        ids.addAll(memberTeams(u.id()));
        return new ArrayList<>(ids);
    }
}
