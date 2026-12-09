package com.sitemonitor.service.userlife;

import com.sitemonitor.service.PermissionCatalog;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.access.TeamAccessGrantService;
import com.sitemonitor.service.access.TeamAccessLevel;
import com.sitemonitor.service.noc.NocOperatorService;
import com.sitemonitor.service.userlife.UserLifecycleQueries.GrantRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import com.sitemonitor.service.userref.UserRef;
import com.sitemonitor.util.TtlMemo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Ayrıcalıklı erişim panosu + etkin erişim açıklayıcısı (Y2 §11, 2026-12-03) — "kim neye güçlü erişime sahip?" sorusunun
 * anlık envanteri. SALT OKUR. Bölümler (kodlar kalıcı — arayüz {@code priv.sec.<code>}):
 * <ul>
 *   <li>{@code global_admins} — yerel ADMIN (kapsamsız; {@code UserService.computeViewTeamIds} → null);</li>
 *   <li>{@code scoped_admins} — AD ADMIN (müdür) + yönettiği takımlar;</li>
 *   <li>{@code audit} — AUDIT hesapları (kurum geneli okuma);</li>
 *   <li>{@code bootstrap} — {@code site.monitor.username} hesabı (etkin olmasa da listelenir);</li>
 *   <li>{@code widened_roles} — matriste hassas eylemi VARSAYILANDAN açılmış rol satırları ({@link PermissionCatalog.Resource#sensitive});</li>
 *   <li>{@code sql_playground} — SQL Playground'u çalıştırabilenler (global yönetici ∧ ADMIN rolünde {@code sql_playground.execute});</li>
 *   <li>{@code secret_reveal} — k6 gizli değer gösterebilenler ({@code ScriptedSecretRevealController.canReveal}: global
 *       yönetici her takımda, kapsamlı müdür yönettiği takımlarda; {@code monitoring.read/view} şart);</li>
 *   <li>{@code noc_operators} — etkin 7/24 takımlarının etkin üyeleri;</li>
 *   <li>{@code write_grants} — süresi dolmamış EDIT / DELETE erişim paylaşımları (süreli / süresiz);</li>
 *   <li>{@code local_accounts} — etkin yerel (AD dışı) hesaplar.</li>
 * </ul>
 * Pasif hesap (bootstrap dışında) listelenmez — giremez. Sabit sorgu sayısı (kullanıcılar + üyelikler + takımlar +
 * paylaşımlar) + izin / 7/24 önbellekleri; sonuç 60 sn bellekte ({@code fresh} en çok 5 sn'de bir yeniden hesaplar).
 */
@Slf4j
@Service
public class PrivilegedAccessService {

    public static final List<String> SECTIONS = List.of("global_admins", "scoped_admins", "audit", "bootstrap",
            "widened_roles", "sql_playground", "secret_reveal", "noc_operators", "write_grants", "local_accounts");

    /** Varsayılandan açılması "genişletme" sayılan roller (ADMIN zaten her şeye sahiptir). */
    static final List<String> NON_ADMIN_ROLES = List.of("TEAM_ADMIN", "USER", "AUDIT");

    static final long CACHE_MS = 60_000L;
    static final long FRESH_MIN_MS = 5_000L;
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final UserLifecycleQueries q;
    private final PermissionService permissions;
    private final TtlMemo<Map<String, Object>> memo = new TtlMemo<>(4);
    private volatile long lastFreshMs = 0L;

    @Autowired(required = false) @Lazy private NocOperatorService nocOperators;
    @Autowired(required = false) @Lazy private TeamAccessGrantService grantService;

    @Value("${site.monitor.username:user}")
    private String bootstrapUsername = "user";

    private Clock clock = Clock.systemUTC();

    public PrivilegedAccessService(UserLifecycleQueries q, PermissionService permissions) {
        this.q = q;
        this.permissions = permissions;
    }

    void setClock(Clock c) { this.clock = c; }
    void setBootstrapUsername(String u) { this.bootstrapUsername = u; }
    void setNocOperators(NocOperatorService s) { this.nocOperators = s; }
    void setGrantService(TeamAccessGrantService s) { this.grantService = s; }

    /** Pano (60 sn bellekli). Kişi kimlikleri {@link UserRef} — global olmayana opak. */
    public Map<String, Object> snapshot(boolean fresh) {
        long now = clock.millis();
        boolean recompute = fresh && now - lastFreshMs >= FRESH_MIN_MS;
        if (recompute) lastFreshMs = now;
        return memo.get("panel", CACHE_MS, recompute, this::compute);
    }

    Map<String, Object> compute() {
        DirectoryModel dir = DirectoryModel.load(q);
        String nowIso = ISO.format(clock.instant());
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> sections = new LinkedHashMap<>();
        for (String s : SECTIONS) sections.put(s, new ArrayList<>());
        List<String> unreadable = new ArrayList<>();
        String boot = bootstrapUsername == null ? "" : bootstrapUsername.trim().toUpperCase(Locale.ROOT);

        boolean sqlAllowed = permissions.allows("ADMIN", "sql_playground.execute", PermissionCatalog.EXECUTE);
        boolean revealAllowed = permissions.allows("ADMIN", "monitoring.read", PermissionCatalog.VIEW);

        for (UserRow u : dir.users()) {
            boolean isBoot = !boot.isEmpty() && u.username() != null && u.username().trim().toUpperCase(Locale.ROOT).equals(boot);
            if (isBoot) sections.get("bootstrap").add(person(u, dir, null));
            if (!u.active()) continue;
            if (dir.globalAdmin(u)) {
                sections.get("global_admins").add(person(u, dir, null));
                if (sqlAllowed) sections.get("sql_playground").add(person(u, dir, null));
                if (revealAllowed) {
                    Map<String, Object> p = person(u, dir, null);
                    p.put("all_teams", true);
                    sections.get("secret_reveal").add(p);
                }
            } else if (dir.scopedAdmin(u)) {
                List<Long> manage = dir.manageTeams(u.id());
                sections.get("scoped_admins").add(person(u, dir, manage));
                if (revealAllowed && manage != null && !manage.isEmpty()) sections.get("secret_reveal").add(person(u, dir, manage));
            } else if ("AUDIT".equals(u.systemRole())) {
                sections.get("audit").add(person(u, dir, null));
            }
            if (!u.ldap()) sections.get("local_accounts").add(person(u, dir, null));
        }

        // 7/24 operatörleri: etkin 7/24 takımlarının etkin üyeleri
        try {
            List<Long> nocTeams = nocOperators == null ? List.of() : nocOperators.teamIds();
            if (nocOperators == null) unreadable.add("noc_operators");
            Set<Long> nt = new LinkedHashSet<>(nocTeams);
            for (UserRow u : dir.users()) {
                if (!u.active()) continue;
                List<Long> hit = new ArrayList<>();
                for (Long t : dir.memberTeams(u.id())) if (nt.contains(t)) hit.add(t);
                if (!hit.isEmpty()) sections.get("noc_operators").add(person(u, dir, hit));
            }
        } catch (RuntimeException e) {
            unreadable.add("noc_operators");
            log.warn("Ayrıcalıklı erişim: 7/24 takımları okunamadı: {}", e.toString());
        }

        // Hassas eylemi varsayılandan açılmış rol satırları
        Map<String, Integer> roleCounts = new HashMap<>();
        for (UserRow u : dir.users()) if (u.active()) roleCounts.merge(u.systemRole() == null ? "" : u.systemRole(), 1, Integer::sum);
        for (String role : NON_ADMIN_ROLES) {
            Map<String, Map<String, Boolean>> defaults = PermissionCatalog.defaultsFor(role);
            for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
                if (r.sensitive == null || r.sensitive.isEmpty()) continue;
                for (String action : r.actions) {
                    if (!r.sensitive.contains(action)) continue;
                    boolean def = Boolean.TRUE.equals(defaults.getOrDefault(r.key, Map.of()).get(action));
                    if (def || !permissions.allows(role, r.key, action)) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("role", role);
                    m.put("resource", r.key);
                    m.put("action", action);
                    m.put("group", r.group);
                    m.put("active_users", roleCounts.getOrDefault(role, 0));
                    sections.get("widened_roles").add(m);
                }
            }
        }

        // EDIT / DELETE erişim paylaşımları (süresi dolmamış)
        try {
            for (GrantRow g : q.allGrants()) {
                TeamAccessLevel lvl = TeamAccessLevel.parse(g.level());
                if (lvl == null || lvl.ordinal() < TeamAccessLevel.EDIT.ordinal()) continue;
                if (g.expiresAt() != null && g.expiresAt().compareTo(nowIso) <= 0) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("grant_id", g.id());
                m.put("owner_team_id", g.ownerTeamId());
                m.put("owner_team_name", dir.teamName(g.ownerTeamId()));
                m.put("grantee_type", g.granteeType());
                m.put("grantee_team_id", g.granteeTeamId());
                m.put("grantee_team_name", dir.teamName(g.granteeTeamId()));
                UserRow gu = dir.user(g.granteeUserId());
                m.put("grantee_user_id", g.granteeUserId());
                m.put("grantee_user_name", gu == null ? null : gu.name());
                m.put("grantee_active", gu == null ? null : gu.active());
                m.put("level", lvl.name());
                m.put("expires_at", g.expiresAt());
                m.put("permanent", g.expiresAt() == null);
                sections.get("write_grants").add(m);
            }
        } catch (RuntimeException e) {
            unreadable.add("write_grants");
            log.warn("Ayrıcalıklı erişim: paylaşımlar okunamadı: {}", e.toString());
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : sections.entrySet()) {
            for (Map<String, Object> row : e.getValue()) row.remove("_team_ids");
            counts.put(e.getKey(), e.getValue().size());
        }
        int never = 0;
        for (UserRow u : dir.users()) if (u.active() && (dir.globalAdmin(u) || dir.scopedAdmin(u) || "AUDIT".equals(u.systemRole()))
                && (u.lastLoginAt() == null || u.lastLoginAt().isBlank())) never++;
        counts.put("privileged_never_logged_in", never);
        out.put("counts", counts);
        out.put("sections", sections);
        out.put("unreadable", unreadable);
        out.put("generated_at", nowIso);
        out.put("sql_playground_role_allowed", sqlAllowed);
        out.put("secret_reveal_role_allowed", revealAllowed);
        return out;
    }

    /** Kişi satırı ({@code id} opak {@link UserRef}). {@code teams}: kapsam / 7/24 takımları (adlı). */
    private static Map<String, Object> person(UserRow u, DirectoryModel dir, List<Long> teams) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", UserRef.of(u.id()));
        m.put("username", u.username());
        m.put("display_name", u.displayName());
        m.put("email", u.email());
        m.put("system_role", u.systemRole());
        m.put("auth_source", u.authSource() == null ? "LOCAL" : u.authSource());
        m.put("active", u.active());
        m.put("last_login_at", blankToNull(u.lastLoginAt()));
        m.put("never_logged_in", blankToNull(u.lastLoginAt()) == null);
        if (teams != null) {
            List<Map<String, Object>> t = new ArrayList<>();
            for (Long id : teams) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("team_id", id);
                tm.put("team_name", dir.teamName(id));
                t.add(tm);
            }
            m.put("teams", t);
        }
        return m;
    }

    // ── Etkin erişim açıklayıcısı ───────────────────────────────────────────────────────

    /**
     * Tek kişinin etkin erişimi, kaynak kaynak: rol + matris, görüş / yönetim kapsamı (birincil / üye / lider / ast),
     * erişim paylaşımları (kişiye / takımına), 7/24 operatörlüğü, gizli değer gösterme, SQL Playground, bootstrap.
     * Kullanıcı yoksa {@code null}.
     */
    public Map<String, Object> effectiveAccess(Long userId) {
        DirectoryModel dir = DirectoryModel.load(q);
        UserRow u = dir.user(userId);
        if (u == null) return null;
        String nowIso = ISO.format(clock.instant());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", person(u, dir, null));
        String role = u.systemRole() == null ? "USER" : u.systemRole();
        boolean global = dir.globalAdmin(u);
        boolean audit = "AUDIT".equals(role);
        out.put("global_admin", global);
        out.put("scoped_admin", dir.scopedAdmin(u));
        out.put("global_viewer", global || audit);
        String boot = bootstrapUsername == null ? "" : bootstrapUsername.trim();
        out.put("bootstrap", !boot.isEmpty() && u.username() != null && u.username().trim().equalsIgnoreCase(boot));
        out.put("can_sign_in", u.active());

        // Rol matrisi: izinli eylem sayısı + hassas izinler
        Map<String, Map<String, Boolean>> snap = permissions.snapshotForRole(role);
        int allowed = 0;
        List<String> sensitive = new ArrayList<>();
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
            for (String a : r.actions) {
                if (!Boolean.TRUE.equals(snap.getOrDefault(r.key, Map.of()).get(a))) continue;
                allowed++;
                if (r.sensitive != null && r.sensitive.contains(a)) sensitive.add(r.key + "." + a);
            }
        }
        Map<String, Object> perms = new LinkedHashMap<>();
        perms.put("role", role);
        perms.put("allowed_actions", allowed);
        perms.put("sensitive", sensitive);
        out.put("permissions", perms);

        // Görüş / yönetim kapsamı
        List<Long> view = dir.viewTeams(userId);
        List<Long> manage = dir.manageTeams(userId);
        Map<Long, List<String>> sources = dir.viewSources(userId);
        out.put("view_all", view == null);
        out.put("manage_all", manage == null);
        out.put("view_teams", teamRows(dir, view, sources));
        out.put("manage_teams", teamRows(dir, manage, sources));

        // Paylaşımlar
        List<Map<String, Object>> grants = new ArrayList<>();
        Set<Long> mine = new LinkedHashSet<>(dir.memberTeams(userId));
        try {
            for (GrantRow g : q.allGrants()) {
                boolean viaUser = g.granteeUserId() != null && g.granteeUserId().equals(userId);
                boolean viaTeam = g.granteeTeamId() != null && mine.contains(g.granteeTeamId());
                if (!viaUser && !viaTeam) continue;
                boolean expired = g.expiresAt() != null && g.expiresAt().compareTo(nowIso) <= 0;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("grant_id", g.id());
                m.put("owner_team_id", g.ownerTeamId());
                m.put("owner_team_name", dir.teamName(g.ownerTeamId()));
                m.put("level", g.level());
                m.put("via", viaUser ? "user" : "team");
                m.put("via_team_id", viaUser ? null : g.granteeTeamId());
                m.put("via_team_name", viaUser ? null : dir.teamName(g.granteeTeamId()));
                m.put("expires_at", g.expiresAt());
                m.put("expired", expired);
                m.put("applies", u.active() && !expired);
                grants.add(m);
            }
            out.put("grants", grants);
        } catch (RuntimeException e) {
            out.put("grants", null);
            out.put("grants_error", true);
        }
        Map<String, Object> effective = new LinkedHashMap<>();
        if (grantService != null) {
            try {
                for (Map.Entry<Long, TeamAccessLevel> e : grantService.levelsFor(userId).entrySet()) {
                    effective.put(String.valueOf(e.getKey()), e.getValue().name());
                }
                out.put("grant_levels", effective);
            } catch (RuntimeException e) {
                out.put("grant_levels", null);
            }
        } else {
            out.put("grant_levels", null);
        }

        // 7/24
        List<Map<String, Object>> noc = new ArrayList<>();
        Boolean nocKnown = nocOperators != null;
        if (nocOperators != null) {
            try {
                for (Long t : nocOperators.operatorTeamsOf(userId)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("team_id", t);
                    m.put("team_name", dir.teamName(t));
                    noc.add(m);
                }
            } catch (RuntimeException e) {
                nocKnown = false;
            }
        }
        out.put("noc_operator_teams", nocKnown ? noc : null);

        // k6 gizli değer + SQL Playground
        boolean revealPerm = permissions.allows(role, "monitoring.read", PermissionCatalog.VIEW);
        Map<String, Object> reveal = new LinkedHashMap<>();
        reveal.put("all_teams", u.active() && revealPerm && global);
        reveal.put("teams", u.active() && revealPerm && dir.scopedAdmin(u) ? teamRows(dir, manage, sources) : List.of());
        out.put("secret_reveal", reveal);
        out.put("sql_playground", u.active() && global && permissions.allows(role, "sql_playground.execute", PermissionCatalog.EXECUTE));
        out.put("generated_at", nowIso);
        return out;
    }

    private static List<Map<String, Object>> teamRows(DirectoryModel dir, List<Long> ids, Map<Long, List<String>> sources) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (ids == null) return out;
        for (Long id : ids) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", id);
            m.put("team_name", dir.teamName(id));
            m.put("sources", sources.getOrDefault(id, List.of()));
            out.add(m);
        }
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /**
     * Pano satırlarını CSV / Excel için düzleştirir: {@code [section, username, display_name, role, auth_source, active,
     * last_login_at, never_logged_in, detail]}. Ayrıntı: takımlar, rol satırı ya da paylaşım.
     */
    @SuppressWarnings("unchecked")
    public static List<List<String>> flatten(Map<String, Object> panel) {
        List<List<String>> rows = new ArrayList<>();
        Object secs = panel == null ? null : panel.get("sections");
        if (!(secs instanceof Map<?, ?> sections)) return rows;
        for (String s : SECTIONS) {
            Object list = sections.get(s);
            if (!(list instanceof List<?> l)) continue;
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> raw)) continue;
                Map<String, Object> m = (Map<String, Object>) raw;
                List<String> r = new ArrayList<>();
                r.add(s);
                if ("widened_roles".equals(s)) {
                    r.add(""); r.add(""); r.add(str(m.get("role"))); r.add(""); r.add(""); r.add(""); r.add("");
                    r.add(str(m.get("resource")) + "." + str(m.get("action")) + " (" + str(m.get("active_users")) + ")");
                } else if ("write_grants".equals(s)) {
                    String who = m.get("grantee_user_name") != null ? str(m.get("grantee_user_name")) : str(m.get("grantee_team_name"));
                    r.add(""); r.add(who); r.add(""); r.add(""); r.add(""); r.add(""); r.add("");
                    r.add(str(m.get("owner_team_name")) + " · " + str(m.get("level")) + " · "
                            + (m.get("expires_at") == null ? "süresiz" : str(m.get("expires_at"))));
                } else {
                    r.add(str(m.get("username")));
                    r.add(str(m.get("display_name")));
                    r.add(str(m.get("system_role")));
                    r.add(str(m.get("auth_source")));
                    r.add(str(m.get("active")));
                    r.add(str(m.get("last_login_at")));
                    r.add(str(m.get("never_logged_in")));
                    StringBuilder d = new StringBuilder();
                    if (Boolean.TRUE.equals(m.get("all_teams"))) d.append("*");
                    if (m.get("teams") instanceof List<?> tl) {
                        for (Object t : tl) if (t instanceof Map<?, ?> tm) {
                            if (d.length() > 0) d.append("; ");
                            d.append(str(tm.get("team_name")));
                        }
                    }
                    r.add(d.toString());
                }
                rows.add(r);
            }
        }
        return rows;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
