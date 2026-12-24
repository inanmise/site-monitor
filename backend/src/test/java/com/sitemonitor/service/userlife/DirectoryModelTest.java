package com.sitemonitor.service.userlife;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.PasswordHistoryRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link DirectoryModel} — kişi yaşam döngüsü ekranlarının (ayrıcalıklı erişim, AD eşitleme bildirimi, paylaşım süresi
 * hatırlatması) bellekteki kapsam modeli. Oturum kapsamını hesaplayan GERÇEK {@link UserService#computeViewTeamIds} /
 * {@link UserService#computeManageTeamIds} ile AYNI veriden beslenir ve her kişi için aynı kümeyi vermek ZORUNDA: ayrışırsa
 * "bu takımı kim yönetir?" sorusu oturumun izin verdiğinden farklı kişilere posta yollar (ya da hiç yollamaz).
 *
 * <p>Dünya: yerel ADMIN (global), AD ADMIN müdür (pasif astı dahil), takımsız TEAM_ADMIN lider, pasif TEAM_ADMIN, AUDIT,
 * USER (birincil + ek üyelik), takımsız USER, astsız ve takımsız AD ADMIN (boş = global DEĞİL), küçük harfli "ldap" kaynağı,
 * birincil takımı ek üyelikte de bulunan kişi.
 */
class DirectoryModelTest {

    private final List<AppUser> users = new ArrayList<>();
    private final List<Team> teams = new ArrayList<>();
    private UserService userService;
    private DirectoryModel model;

    private AppUser user(long id, String role, String source, boolean active, Long team, Long manager, Long... extra) {
        AppUser u = new AppUser();
        u.setId(id);
        u.setUsername("N" + id);
        u.setDisplayName("Kişi " + id);
        u.setSystemRole(role);
        u.setAuthSource(source);
        u.setActive(active);
        u.setTeamId(team);
        u.setManagerId(manager);
        u.setTeamIds(new LinkedHashSet<>(List.of(extra)));
        users.add(u);
        return u;
    }

    private void team(long id, String name, boolean active, Long leader) {
        Team t = new Team();
        t.setId(id);
        t.setName(name);
        t.setActive(active);
        t.setLeaderId(leader);
        teams.add(t);
    }

    @BeforeEach
    void setUp() {
        team(1, "Ödeme Sistemleri", true, 3L);
        team(2, "Kart Ödemeleri", true, 7L);
        team(3, "Altyapı", true, null);
        team(4, "Kapanan Takım", false, 3L);

        user(1, "ADMIN", "LOCAL", true, null, null);                 // yerel / kurulum yöneticisi → global
        user(2, "ADMIN", "LDAP", true, 3L, null);                    // AD müdürü: kendi takımı 3 + astlarının takımları
        user(3, "TEAM_ADMIN", "LOCAL", true, null, null);            // takımsız lider: 1 ve (pasif) 4 numaralı takımlar
        user(4, "AUDIT", "LDAP", true, 1L, null);                    // görüş global, yönetim yok
        user(5, "USER", "LDAP", true, 1L, 2L, 2L);                   // müdür 2'nin astı, ek üyelik takım 2
        user(6, "USER", "LDAP", false, 4L, 2L);                      // müdür 2'nin PASİF astı (yine kapsamda)
        user(7, "TEAM_ADMIN", "LDAP", false, 2L, null);              // PASİF takım lideri
        user(8, "USER", "LDAP", true, null, null);                   // takımsız kişi
        user(9, "ADMIN", "LDAP", true, null, null);                  // astsız + takımsız müdür → BOŞ liste, global değil
        user(10, "ADMIN", "ldap", true, 3L, null);                   // küçük harfli kaynak da AD sayılır
        user(11, "USER", "LOCAL", true, 2L, null, 2L, 3L);           // birincil takım ek üyelikte de var

        AppUserRepository userRepo = mock(AppUserRepository.class);
        TeamRepository teamRepo = mock(TeamRepository.class);
        when(userRepo.findByManagerId(anyLong())).thenAnswer(inv -> {
            long m = inv.getArgument(0);
            return users.stream().filter(u -> u.getManagerId() != null && u.getManagerId() == m).toList();
        });
        when(teamRepo.findByLeaderId(anyLong())).thenAnswer(inv -> {
            long l = inv.getArgument(0);
            return teams.stream().filter(t -> t.getLeaderId() != null && t.getLeaderId() == l).toList();
        });
        userService = new UserService(userRepo, teamRepo, mock(CertificateInventoryRepository.class),
                mock(EscalationContactRepository.class), mock(PasswordHistoryRepository.class));

        // Aynı dünya, kişi yaşam döngüsü sorgularının biçimiyle (birincil + app_user_teams satırları + takımlar)
        List<UserRow> rows = users.stream().map(u -> new UserRow(u.getId(), u.getUsername(), u.getDisplayName(),
                u.getUsername().toLowerCase() + "@x.com", u.getSystemRole(), u.getAuthSource(), Boolean.TRUE.equals(u.getActive()),
                u.getTeamId(), u.getManagerId(), null, null, null)).toList();
        List<long[]> memberships = new ArrayList<>();
        for (AppUser u : users) for (Long t : u.getTeamIds()) memberships.add(new long[]{u.getId(), t});
        List<TeamRow> teamRows = teams.stream().map(t -> new TeamRow(t.getId(), t.getName(), Boolean.TRUE.equals(t.getActive()),
                t.getLeaderId(), null, null)).toList();
        model = new DirectoryModel(rows, memberships, teamRows);
    }

    private static Set<Long> set(List<Long> l) {
        return l == null ? null : new HashSet<>(l);
    }

    @Test
    @DisplayName("her kişi için görüş ve yönetim kümesi UserService ile aynı (global = null, boş = boş)")
    void scopesEqualUserService() {
        for (AppUser u : users) {
            assertThat(set(model.viewTeams(u.getId())))
                    .as("görüş kapsamı, kişi %d (%s/%s)", u.getId(), u.getSystemRole(), u.getAuthSource())
                    .isEqualTo(set(userService.computeViewTeamIds(u)));
            assertThat(set(model.manageTeams(u.getId())))
                    .as("yönetim kapsamı, kişi %d (%s/%s)", u.getId(), u.getSystemRole(), u.getAuthSource())
                    .isEqualTo(set(userService.computeManageTeamIds(u)));
        }
    }

    @Test
    @DisplayName("beklenen kümeler — iki tarafın birlikte yanlış olmasına karşı sabit değerler")
    void expectedScopes() {
        assertThat(model.viewTeams(1L)).isNull();                        // yerel ADMIN
        assertThat(model.manageTeams(1L)).isNull();
        assertThat(set(model.manageTeams(2L))).containsExactlyInAnyOrder(3L, 1L, 2L, 4L);   // pasif astın takımı 4 de
        assertThat(set(model.manageTeams(3L))).containsExactlyInAnyOrder(1L, 4L);
        assertThat(model.viewTeams(4L)).isNull();                        // AUDIT
        assertThat(model.manageTeams(4L)).isEmpty();
        assertThat(set(model.viewTeams(5L))).containsExactlyInAnyOrder(1L, 2L);
        assertThat(model.manageTeams(5L)).isEmpty();
        assertThat(set(model.manageTeams(7L))).containsExactly(2L);       // pasif lider yine "yöneten" sayılır
        assertThat(model.viewTeams(8L)).isEmpty();
        assertThat(model.manageTeams(8L)).isEmpty();
        assertThat(model.viewTeams(9L)).isNotNull().isEmpty();            // boş liste ≠ global
        assertThat(model.manageTeams(9L)).isNotNull().isEmpty();
        assertThat(set(model.manageTeams(10L))).containsExactly(3L);
        assertThat(model.viewTeams(999L)).isEmpty();                     // bilinmeyen kişi kapsamsız
        assertThat(model.manageTeams(999L)).isEmpty();
    }

    @Test
    @DisplayName("scopedManagersOf = oturum kapsamında takımı yöneten kişiler; global yönetici hariç, pasif dahil (çağıran süzer)")
    void scopedManagersAgreeWithSessionScope() {
        for (Team t : teams) {
            Set<Long> fromSession = users.stream()
                    .filter(u -> {
                        List<Long> m = userService.computeManageTeamIds(u);
                        return m != null && m.contains(t.getId());
                    })
                    .map(AppUser::getId).collect(Collectors.toSet());
            assertThat(model.scopedManagersOf(t.getId())).as("takım %d", t.getId()).isEqualTo(fromSession);
        }
        assertThat(model.scopedManagersOf(1L)).containsExactlyInAnyOrder(2L, 3L);
        assertThat(model.scopedManagersOf(2L)).containsExactlyInAnyOrder(2L, 7L);
        assertThat(model.scopedManagersOf(3L)).containsExactlyInAnyOrder(2L, 10L);
        assertThat(model.scopedManagersOf(4L)).containsExactlyInAnyOrder(2L, 3L);
        assertThat(model.scopedManagersOf(1L)).doesNotContain(1L, 4L);   // global ADMIN ve AUDIT asla
        assertThat(model.scopedManagersOf(null)).isEmpty();
        assertThat(model.scopedManagersOf(42L)).isEmpty();
    }

    @Test
    @DisplayName("globalAdmin / scopedAdmin ayrımı kaynak alanından (LDAP harf duyarsız)")
    void adminKinds() {
        assertThat(model.globalAdmin(model.user(1L))).isTrue();
        assertThat(model.scopedAdmin(model.user(1L))).isFalse();
        assertThat(model.globalAdmin(model.user(2L))).isFalse();
        assertThat(model.scopedAdmin(model.user(2L))).isTrue();
        assertThat(model.scopedAdmin(model.user(10L))).isTrue();
        assertThat(model.globalAdmin(model.user(4L))).isFalse();         // AUDIT yönetici değil
        assertThat(model.scopedAdmin(model.user(3L))).isFalse();
        assertThat(model.globalAdmin(null)).isFalse();
    }

    @Test
    @DisplayName("viewSources: birincil, ek üyelik, liderlik, ast — birincil ek üyelikte tekrar 'member' sayılmaz")
    void viewSources() {
        assertThat(model.viewSources(2L)).isEqualTo(Map.of(
                3L, List.of(DirectoryModel.SRC_PRIMARY),
                1L, List.of(DirectoryModel.SRC_SUBORDINATE),
                2L, List.of(DirectoryModel.SRC_SUBORDINATE),
                4L, List.of(DirectoryModel.SRC_SUBORDINATE)));
        assertThat(model.viewSources(3L)).isEqualTo(Map.of(
                1L, List.of(DirectoryModel.SRC_LEADER),
                4L, List.of(DirectoryModel.SRC_LEADER)));
        assertThat(model.viewSources(5L)).isEqualTo(Map.of(
                1L, List.of(DirectoryModel.SRC_PRIMARY),
                2L, List.of(DirectoryModel.SRC_MEMBER)));
        assertThat(model.viewSources(11L)).isEqualTo(Map.of(
                2L, List.of(DirectoryModel.SRC_PRIMARY),
                3L, List.of(DirectoryModel.SRC_MEMBER)));
        // USER'ın lider olduğu takım (liderlik yalnız TEAM_ADMIN rolünde kaynak) ve astsız kişiler
        assertThat(model.viewSources(8L)).isEmpty();
        assertThat(model.viewSources(999L)).isEmpty();
        // görüş kümesi ile kaynak anahtarları aynı takımlar (global olmayan kişilerde)
        for (AppUser u : users) {
            List<Long> view = model.viewTeams(u.getId());
            if (view == null || "AUDIT".equals(u.getSystemRole())) continue;
            assertThat(model.viewSources(u.getId()).keySet()).as("kişi %d", u.getId()).isEqualTo(new HashSet<>(view));
        }
    }

    @Test
    @DisplayName("memberTeams birincili önce verir, ek üyelik tekrarını düşürür")
    void memberTeamsOrder() {
        assertThat(model.memberTeams(11L)).containsExactly(2L, 3L);
        assertThat(model.memberTeams(5L)).containsExactly(1L, 2L);
        assertThat(model.memberTeams(8L)).isEmpty();
        assertThat(model.teamName(1L)).isEqualTo("Ödeme Sistemleri");
        assertThat(model.teamName(null)).isNull();
        assertThat(model.user(null)).isNull();
    }
}
