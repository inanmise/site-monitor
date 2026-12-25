package com.sitemonitor.service;

import com.sitemonitor.support.TeamRefs;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Takım panosu (Kişisel Panom P-A, 2026-12-25) takım silme / taşıma akışında: etki önizlemesi yayındaki panoyu BİLGİ olarak
 * sayar (silmeyi engellemez — takım silinince onaydan sonra silinir); "Taşı" panoyu hedefe geçirir, hedefte yayındaki pano
 * varsa HEDEFİNKİ KALIR ve kaynağınki silinip {@code team_dashboard_kept} sayılır. Gerçek tablolar (H2).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class TeamAdminTeamDashboardTest {

    @Autowired DataSource dataSource;
    @Autowired TeamRepository teamRepo;
    @Autowired AppUserRepository userRepo;
    @Autowired CertificateInventoryRepository inventoryRepo;
    @Autowired EscalationContactRepository contactRepo;
    @Autowired NotificationGroupRepository groupRepo;
    @Autowired AlertEventRepository alertRepo;
    @Autowired HttpMonitorRepository httpRepo;
    @Autowired PortMonitorRepository portRepo;
    @Autowired PingMonitorRepository pingRepo;
    @Autowired DnsMonitorRepository dnsRepo;
    @Autowired KeywordMonitorRepository keywordRepo;
    @Autowired PageMonitorRepository pageRepo;
    @Autowired PageSpeedMonitorRepository pageSpeedRepo;
    @Autowired ScriptedMonitorRepository scriptedRepo;
    @Autowired DomainMonitorRepository domainRepo;

    TeamAdminService service;
    JdbcTemplate jdbc;
    Long a, b;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        service = new TeamAdminService(teamRepo, userRepo, inventoryRepo, contactRepo, groupRepo, alertRepo, httpRepo, portRepo,
                pingRepo, dnsRepo, keywordRepo, pageRepo, pageSpeedRepo, scriptedRepo, domainRepo);
        service.setJdbc(jdbc);
        a = team("Kaynak Ekip");
        b = team("Hedef Ekip");
    }

    private Long team(String name) {
        Team t = new Team();
        t.setName(name);
        t.setActive(true);
        Long id = teamRepo.saveAndFlush(t).getId();
        TeamRefs.clear(jdbc, id);   // paylaşılan bağlamda başka testlerden kalmış yabancı satırlar (bkz. TeamRefs)
        return id;
    }

    private void dashboard(Long team, String name) {
        jdbc.update("INSERT INTO team_dashboards (team_id, name, layout_json, published_by_name, published_at, version) "
                + "VALUES (?, ?, ?, ?, ?, 0)", team, name, "{\"v\":1,\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]}",
                "Ayşe Yılmaz", "2026-12-25T08:00:00");
    }

    @Test
    @DisplayName("etki: yayındaki pano sayılır; BİLGİ — takımı 'dolu' yapmaz (silmeyi engellemez)")
    void impactCountsDashboardWithoutBlocking() {
        assertThat(service.impact(a)).containsEntry("team_dashboard", 0L);
        dashboard(a, "Vardiya panosu");
        Map<String, Object> r = service.impact(a);
        assertThat(r).containsEntry("team_dashboard", 1L);
        assertThat(r.get("empty")).isEqualTo(true);
    }

    @Test
    @DisplayName("taşı: hedefte yayın yoksa pano hedefe geçer")
    void moveAllMovesDashboard() {
        dashboard(a, "Kaynak panosu");
        Map<String, Integer> moved = service.moveAll(a, b);
        assertThat(moved).containsEntry("team_dashboard", 1).doesNotContainKey("team_dashboard_kept");
        assertThat(jdbc.queryForObject("SELECT name FROM team_dashboards WHERE team_id = ?", String.class, b)).isEqualTo("Kaynak panosu");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team_dashboards WHERE team_id = ?", Long.class, a)).isZero();
    }

    @Test
    @DisplayName("taşı: hedefte yayındaki pano varsa HEDEFİNKİ KALIR, kaynağınki silinir ve sayılır")
    void moveAllTargetWins() {
        dashboard(a, "Kaynak panosu");
        dashboard(b, "Hedefin panosu");
        Map<String, Integer> moved = service.moveAll(a, b);
        assertThat(moved).containsEntry("team_dashboard_kept", 1).doesNotContainKey("team_dashboard");
        assertThat(jdbc.queryForObject("SELECT name FROM team_dashboards WHERE team_id = ?", String.class, b)).isEqualTo("Hedefin panosu");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team_dashboards WHERE team_id = ?", Long.class, a)).isZero();
    }

    @Test
    @DisplayName("taşı: kaynakta pano yoksa anahtar yazılmaz")
    void moveAllWithoutDashboard() {
        assertThat(service.moveAll(a, b)).doesNotContainKeys("team_dashboard", "team_dashboard_kept");
    }
}
