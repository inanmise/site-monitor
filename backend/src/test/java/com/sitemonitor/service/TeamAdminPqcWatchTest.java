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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kuantum tedarikçi izleme listesi (2026-12-11, paket B inceleme) ve takım yönetimi: etki önizlemesi listeyi BİLGİ olarak
 * sayar (takımı dolu saymaz), "Taşı" satırları ve günlük kayıtları hedefe taşır; hedefte aynı ana bilgisayar ya da takım
 * başına sınır aşımı 409 verir ve hiçbir şey taşınmaz. Gerçek tablolar (H2).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class TeamAdminPqcWatchTest {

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

    private long host(Long team, String host) {
        jdbc.update("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, created_ms, updated_ms) VALUES (?, ?, 443, FALSE, 1, 1)",
                team, host);
        return jdbc.queryForObject("SELECT id FROM pqc_watch_hosts WHERE team_id = ? AND host = ?", Long.class, team, host);
    }

    private long count(Long team) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = ?", Long.class, team);
    }

    @Test
    @DisplayName("etki: tedarikçi listesi bilgi olarak sayılır, takımı dolu saymaz")
    void impactCountsWatchListAsInformation() {
        host(a, "tedarikci.example.com");
        Map<String, Object> r = service.impact(a);
        assertThat(r.get("pqc_watch")).isEqualTo(1L);
        assertThat(r.get("empty")).isEqualTo(true);
        assertThat(service.impact(b).get("pqc_watch")).isEqualTo(0L);
    }

    @Test
    @DisplayName("taşı: satırlar ve günlük kayıtlar hedefe geçer")
    void moveAllMovesHostsAndDaily() {
        long id = host(a, "tedarikci.example.com");
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms) VALUES (?, ?, '2026-12-11', 'OK', 1)", id, a);

        Map<String, Integer> moved = service.moveAll(a, b);

        assertThat(moved.get("pqc_watch")).isEqualTo(1);
        assertThat(count(a)).isZero();
        assertThat(count(b)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT team_id FROM pqc_watch_daily WHERE host_id = ?", Long.class, id)).isEqualTo(b);
    }

    @Test
    @DisplayName("taşı: hedefte aynı ana bilgisayar varsa 409, hiçbir şey taşınmaz")
    void moveClashRefused() {
        host(a, "ortak.example.com");
        host(b, "ortak.example.com");
        assertThatThrownBy(() -> service.moveAll(a, b))
                .isInstanceOf(TeamAdminService.MoveConflictException.class)
                .hasFieldOrPropertyWithValue("code", "TEAM_MOVE_PQC_WATCH_CLASH")
                .hasMessageContaining("ortak.example.com:443");
        assertThat(count(a)).isEqualTo(1);
    }

    @Test
    @DisplayName("taşı: hedef takım başına sınırı aşarsa 409, hiçbir şey taşınmaz")
    void moveOverLimitRefused() {
        host(a, "fazla.example.com");
        for (int i = 0; i < com.sitemonitor.service.crypto.PqcWatchService.MAX_PER_TEAM; i++) host(b, "h" + i + ".example.com");
        assertThatThrownBy(() -> service.moveAll(a, b))
                .isInstanceOf(TeamAdminService.MoveConflictException.class)
                .hasFieldOrPropertyWithValue("code", "TEAM_MOVE_PQC_WATCH_LIMIT");
        assertThat(count(a)).isEqualTo(1);
    }
}
