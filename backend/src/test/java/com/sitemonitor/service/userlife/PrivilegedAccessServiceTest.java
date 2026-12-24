package com.sitemonitor.service.userlife;

import com.sitemonitor.service.PermissionCatalog;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.access.TeamAccessGrantService;
import com.sitemonitor.service.access.TeamAccessLevel;
import com.sitemonitor.service.noc.NocOperatorService;
import com.sitemonitor.service.userlife.UserLifecycleQueries.GrantRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import com.sitemonitor.service.userref.UserRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ayrıcalıklı erişim panosu (Y2 §11): bölümler doğru kişileri sayar, pasif hesap (bootstrap dışında) listelenmez, okunamayan
 * bölüm ADIYLA {@code unreadable} listesine girer (sessizce boş kalmaz), sonuç bellekte tutulur ve {@code fresh} en çok 5 sn'de
 * bir yeniden hesaplar. Etkin erişim açıklayıcısında okunamayan parçalar {@code null} döner ("yok" değil).
 */
class PrivilegedAccessServiceTest {

    /** Elle ilerletilen saat (yalnız {@code fresh} kısıtı için). */
    static final class MutableClock extends Clock {
        final AtomicLong ms;

        MutableClock(long start) { this.ms = new AtomicLong(start); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(ms.get()); }
        @Override public long millis() { return ms.get(); }
    }

    static final long T0 = Instant.parse("2026-12-03T08:00:00Z").toEpochMilli();

    UserLifecycleQueries q;
    PermissionService perms;
    NocOperatorService noc;
    MutableClock clock;
    PrivilegedAccessService svc;

    static UserRow user(long id, String username, String role, String auth, boolean active, Long team, Long manager,
                        String lastLogin) {
        return new UserRow(id, username, "Ad " + id, username.toLowerCase() + "@x.com", role, auth, active, team, manager, null,
                lastLogin, null);
    }

    @BeforeEach
    void setUp() {
        q = mock(UserLifecycleQueries.class);
        perms = mock(PermissionService.class);
        noc = mock(NocOperatorService.class);
        when(q.allUsers()).thenReturn(List.of(
                user(1, "admin", "ADMIN", "LOCAL", true, null, null, "2026-12-01T08:00:00"),
                user(2, "N2", "ADMIN", "LDAP", true, 3L, null, null),            // kapsamlı müdür, hiç girmemiş
                user(3, "N3", "AUDIT", "LDAP", true, 1L, null, "2026-11-30T08:00:00"),
                user(4, "yerel", "USER", "LOCAL", true, 1L, null, "2026-11-29T08:00:00"),
                user(5, "eskiadmin", "ADMIN", "LOCAL", false, null, null, null), // pasif global yönetici
                user(6, "user", "ADMIN", "LOCAL", false, null, null, null),      // pasif bootstrap hesabı
                user(7, "N7", "USER", "LDAP", true, 2L, null, null)));
        when(q.allMemberships()).thenReturn(List.of(new long[] {7, 1}));
        when(q.teams()).thenReturn(List.of(
                new TeamRow(1, "NOC", true, null, null, null),
                new TeamRow(2, "Ödeme", true, null, null, null),
                new TeamRow(3, "Altyapı", true, null, null, null)));
        when(q.allGrants()).thenReturn(List.of());
        when(perms.allows("ADMIN", "sql_playground.execute", PermissionCatalog.EXECUTE)).thenReturn(true);
        when(perms.allows("ADMIN", "monitoring.read", PermissionCatalog.VIEW)).thenReturn(true);
        when(noc.teamIds()).thenReturn(List.of(1L));

        svc = new PrivilegedAccessService(q, perms);
        clock = new MutableClock(T0);
        svc.setClock(clock);
        svc.setBootstrapUsername("user");
        svc.setNocOperators(noc);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> section(Map<String, Object> panel, String code) {
        return ((Map<String, List<Map<String, Object>>>) panel.get("sections")).get(code);
    }

    static List<Object> ids(List<Map<String, Object>> rows) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(r.get("id"));
        return out;
    }

    static UserRef ref(long id) { return UserRef.of(id); }

    @Test
    void sections_countTheRightPeople_passiveOnlyAsBootstrap() {
        Map<String, Object> p = svc.compute();

        assertThat(ids(section(p, "global_admins"))).containsExactly(ref(1));
        assertThat(ids(section(p, "scoped_admins"))).containsExactly(ref(2));
        assertThat(section(p, "scoped_admins").get(0).get("teams"))
                .isEqualTo(List.of(Map.of("team_id", 3L, "team_name", "Altyapı")));
        assertThat(ids(section(p, "audit"))).containsExactly(ref(3));
        // Pasif bootstrap hesabı yine de listelenir; pasif yerel ADMIN HİÇBİR bölümde yok.
        assertThat(ids(section(p, "bootstrap"))).containsExactly(ref(6));
        assertThat(section(p, "bootstrap").get(0).get("active")).isEqualTo(false);
        assertThat(ids(section(p, "local_accounts"))).containsExactly(ref(1), ref(4));
        for (String s : PrivilegedAccessService.SECTIONS) {
            if (!"bootstrap".equals(s)) assertThat(ids(section(p, s))).doesNotContain(ref(5), ref(6));
        }
        assertThat(ids(section(p, "sql_playground"))).containsExactly(ref(1));
        assertThat(ids(section(p, "secret_reveal"))).containsExactly(ref(1), ref(2));
        assertThat(section(p, "secret_reveal").get(0).get("all_teams")).isEqualTo(true);
        // 7/24: etkin takımın (1) etkin üyeleri — birincil (3, 4) ve ek üyelik (7).
        assertThat(ids(section(p, "noc_operators"))).containsExactly(ref(3), ref(4), ref(7));
        assertThat(p.get("unreadable")).isEqualTo(List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) p.get("counts");
        assertThat(counts.get("global_admins")).isEqualTo(1);
        assertThat(counts.get("noc_operators")).isEqualTo(3);
        // Hiç girmemiş etkin ayrıcalıklı hesap: yalnız kapsamlı müdür (2).
        assertThat(counts.get("privileged_never_logged_in")).isEqualTo(1);
    }

    @Test
    void roleWithoutPermission_hasNoSqlOrRevealRows() {
        when(perms.allows("ADMIN", "sql_playground.execute", PermissionCatalog.EXECUTE)).thenReturn(false);
        when(perms.allows("ADMIN", "monitoring.read", PermissionCatalog.VIEW)).thenReturn(false);
        Map<String, Object> p = svc.compute();
        assertThat(section(p, "sql_playground")).isEmpty();
        assertThat(section(p, "secret_reveal")).isEmpty();
        assertThat(p.get("sql_playground_role_allowed")).isEqualTo(false);
        assertThat(p.get("secret_reveal_role_allowed")).isEqualTo(false);
    }

    @Test
    void widenedRole_listedWithActiveUserCount() {
        // Katalogdan USER rolünde varsayılan KAPALI ilk hassas eylemi bul ve matriste aç.
        PermissionCatalog.Resource target = null;
        String action = null;
        Map<String, Map<String, Boolean>> defaults = PermissionCatalog.defaultsFor("USER");
        outer:
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
            if (r.sensitive == null) continue;
            for (String a : r.actions) {
                if (r.sensitive.contains(a) && !Boolean.TRUE.equals(defaults.getOrDefault(r.key, Map.of()).get(a))) {
                    target = r;
                    action = a;
                    break outer;
                }
            }
        }
        assertThat(target).as("katalogda USER için kapalı bir hassas eylem olmalı").isNotNull();
        when(perms.allows("USER", target.key, action)).thenReturn(true);

        List<Map<String, Object>> rows = section(svc.compute(), "widened_roles");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("role", "USER").containsEntry("resource", target.key)
                .containsEntry("action", action).containsEntry("active_users", 2); // etkin USER: 4 ve 7
    }

    @Test
    void writeGrants_onlyLiveEditOrDelete() {
        when(q.allGrants()).thenReturn(List.of(
                new GrantRow(10, 1, "TEAM", 2L, null, "EDIT", "2027-01-01T20:59:59", "admin"),
                new GrantRow(11, 1, "TEAM", 2L, null, "VIEW", null, "admin"),
                new GrantRow(12, 2, "USER", null, 4L, "DELETE", "2026-12-01T20:59:59", "admin"), // süresi dolmuş
                new GrantRow(13, 3, "USER", null, 7L, "DELETE", null, "admin")));
        List<Map<String, Object>> rows = section(svc.compute(), "write_grants");
        assertThat(rows).extracting(m -> m.get("grant_id")).containsExactly(10L, 13L);
        assertThat(rows.get(0)).containsEntry("permanent", false).containsEntry("grantee_team_name", "Ödeme")
                .containsEntry("owner_team_name", "NOC");
        assertThat(rows.get(1)).containsEntry("permanent", true).containsEntry("grantee_user_name", "Ad 7")
                .containsEntry("level", "DELETE");
    }

    @Test
    void unreadableSections_areNamed_neverSilentlyEmpty() {
        // 7/24 servisi yok → "noc_operators" okunamadı.
        svc.setNocOperators(null);
        Map<String, Object> p = svc.compute();
        assertThat(p.get("unreadable")).isEqualTo(List.of("noc_operators"));
        assertThat(section(p, "noc_operators")).isEmpty();

        // 7/24 servisi hata atar + paylaşımlar okunamaz → ikisi de adıyla.
        svc.setNocOperators(noc);
        when(noc.teamIds()).thenThrow(new IllegalStateException("db"));
        when(q.allGrants()).thenThrow(new IllegalStateException("db"));
        p = svc.compute();
        assertThat(p.get("unreadable")).isEqualTo(List.of("noc_operators", "write_grants"));
        // Diğer bölümler yine dolu.
        assertThat(ids(section(p, "global_admins"))).containsExactly(ref(1));
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) p.get("counts");
        assertThat(counts).containsKeys(PrivilegedAccessService.SECTIONS.toArray(new String[0]));
    }

    @Test
    void memo_cachedAndFreshThrottledToFiveSeconds() {
        Map<String, Object> a = svc.snapshot(false);
        Map<String, Object> b = svc.snapshot(false);
        assertThat(b).isSameAs(a);
        verify(q, times(1)).allUsers();

        // İlk fresh → yeniden hesaplar.
        Map<String, Object> c = svc.snapshot(true);
        assertThat(c).isNotSameAs(a);
        verify(q, times(2)).allUsers();
        // 5 sn dolmadan yeni fresh → bellekten.
        clock.ms.addAndGet(PrivilegedAccessService.FRESH_MIN_MS - 1);
        assertThat(svc.snapshot(true)).isSameAs(c);
        verify(q, times(2)).allUsers();
        // 5 sn doldu → yeniden.
        clock.ms.addAndGet(1);
        assertThat(svc.snapshot(true)).isNotSameAs(c);
        verify(q, times(3)).allUsers();
        assertThat(PrivilegedAccessService.CACHE_MS).isEqualTo(60_000L);
    }

    @Test
    void effectiveAccess_unreadablePartsAreNull_notEmpty() {
        when(perms.snapshotForRole("USER")).thenReturn(Map.of());
        when(q.allGrants()).thenThrow(new IllegalStateException("db"));
        when(noc.operatorTeamsOf(4L)).thenThrow(new IllegalStateException("db"));
        Map<String, Object> e = svc.effectiveAccess(4L);
        assertThat(e).containsEntry("grants", null).containsEntry("grants_error", true)
                .containsEntry("noc_operator_teams", null)
                .containsEntry("grant_levels", null); // paylaşım servisi bağlı değil
        assertThat(e.get("global_admin")).isEqualTo(false);
        assertThat(e.get("can_sign_in")).isEqualTo(true);

        // Okunabilen durumda boş liste = gerçekten "yok".
        // Önceki taslak fırlatıyor: doReturn ile yeniden bağla (when(...) eski taslağı çağırırdı).
        doReturn(List.of()).when(q).allGrants();
        doReturn(List.of(1L)).when(noc).operatorTeamsOf(4L);
        TeamAccessGrantService grants = mock(TeamAccessGrantService.class);
        when(grants.levelsFor(anyLong())).thenReturn(Map.of(2L, TeamAccessLevel.EDIT));
        svc.setGrantService(grants);
        e = svc.effectiveAccess(4L);
        assertThat(e.get("grants")).isEqualTo(List.of());
        assertThat(e.get("noc_operator_teams")).isEqualTo(List.of(Map.of("team_id", 1L, "team_name", "NOC")));
        assertThat(e.get("grant_levels")).isEqualTo(Map.of("2", "EDIT"));

        assertThat(svc.effectiveAccess(999L)).isNull();
    }
}
