package com.sitemonitor.service;

import com.sitemonitor.support.TeamRefs;
import com.sitemonitor.model.DomainMonitor;
import com.sitemonitor.model.HeartbeatMonitor;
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

/**
 * Nabız izlemesi (12. tür, 2026-11-26) ve takım yönetimi: etki önizlemesi izlemeyi HEARTBEAT türünde sayar (takım boş
 * sayılmaz), takım sayaçları aktif nabız izlemesini sayar, "Taşı" izlemeyi hedefe taşır. Ad TÜM takımlarda tekil olduğundan
 * ad çakışması planı yoktur. Canlı durum / anahtar kolonları varlık kaydıyla YAZILMAZ — taşıma onları korur. Gerçek
 * tablolar (H2; {@code TeamAdminDbQueryTest} emsali).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class TeamAdminHeartbeatTest {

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
    @Autowired HeartbeatMonitorRepository heartbeatRepo;

    TeamAdminService service;
    JdbcTemplate jdbc;
    Long a, b;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        service = new TeamAdminService(teamRepo, userRepo, inventoryRepo, contactRepo, groupRepo, alertRepo, httpRepo, portRepo,
                pingRepo, dnsRepo, keywordRepo, pageRepo, pageSpeedRepo, scriptedRepo, domainRepo);
        service.setJdbc(jdbc);
        service.setHeartbeatRepo(heartbeatRepo);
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

    private HeartbeatMonitor hb(Long team, String name, String publicId) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setTeamId(team);
        m.setName(name);
        m.setActive(true);
        m.setPublicId(publicId);
        m.setArmedMs(1_700_000_000_000L);
        return heartbeatRepo.saveAndFlush(m);
    }

    @Test
    @DisplayName("etki: nabız izlemesi HEARTBEAT türünde sayılır, takım boş sayılmaz; sayaç aktif nabız izlemesini sayar")
    void impactAndStatsCountHeartbeat() {
        assertThat(service.impact(a).get("empty")).isEqualTo(true);
        hb(a, "Gece yedeği", "hb_AAAAAAAAAAAAAAAAAAAAAA");

        Map<String, Object> r = service.impact(a);
        assertThat(r.get("empty")).isEqualTo(false);
        assertThat(String.valueOf(r.get("monitors_by_type"))).contains("HEARTBEAT=1");
        assertThat(String.valueOf(r.get("monitors"))).contains("HEARTBEAT: Gece yedeği");
        assertThat(service.stats().get(a)).containsEntry("monitors", 1);
        assertThat(service.stats().get(b)).containsEntry("monitors", 0);
    }

    @Test
    @DisplayName("sıra bağımlılığı (2026-12-23): başka testten kalmış, yeni takımın id'sini taşıyan satır temizlenir; takım boş sayılır")
    void leftoverRowOfAnotherTestIsCleared() {
        Team t = new Team();
        t.setName("Kalıntılı Ekip");
        t.setActive(true);
        Long id = teamRepo.saveAndFlush(t).getId();
        DomainMonitor leftover = new DomainMonitor();   // ör. işlem dışında kalıcı yazıp silmeyen bir test
        leftover.setName("Kalıntı");
        leftover.setDomain("kalinti.com.tr");
        leftover.setTeamId(id);
        leftover.setActive(true);
        domainRepo.saveAndFlush(leftover);
        assertThat(service.impact(id).get("empty")).isEqualTo(false);
        assertThat(TeamRefs.clear(jdbc, id)).isPositive();
        assertThat(service.impact(id).get("empty")).isEqualTo(true);
    }

    @Test
    @DisplayName("taşı: nabız izlemesi hedefe geçer; canlı durum (son sinyal, kurulma anı) varlık kaydıyla ezilmez")
    void moveAllMovesHeartbeatAndKeepsLiveState() {
        HeartbeatMonitor m = hb(a, "Gece yedeği", "hb_BBBBBBBBBBBBBBBBBBBBBB");
        // Canlı durumu yalnız hedefli UPDATE yazar (ping yolu) — taşıma bu kolonlara dokunmamalı.
        heartbeatRepo.recordSuccess(m.getId(), 1_700_000_100_000L, false, "r1", 2_000L, 0, "tamam", "10.0.0.5", 1_700_003_700_000L);

        Map<String, Integer> moved = service.moveAll(a, b);
        heartbeatRepo.flush();   // izleme varlık kaydıyla taşınır — JDBC okumasından önce yazılsın
        assertThat(moved.get("monitors")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT team_id FROM heartbeat_monitors WHERE id = ?", Long.class, m.getId())).isEqualTo(b);
        assertThat(jdbc.queryForObject("SELECT last_success_ms FROM heartbeat_monitors WHERE id = ?", Long.class, m.getId()))
                .isEqualTo(1_700_000_100_000L);
        assertThat(jdbc.queryForObject("SELECT armed_ms FROM heartbeat_monitors WHERE id = ?", Long.class, m.getId()))
                .isEqualTo(1_700_000_000_000L);
        assertThat(service.impact(a).get("empty")).isEqualTo(true);
    }
}
