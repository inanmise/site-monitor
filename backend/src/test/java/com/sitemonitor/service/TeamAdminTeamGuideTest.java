package com.sitemonitor.service;

import com.sitemonitor.support.TeamRefs;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TeamGuide;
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
 * İ3 inceleme #11 (2026-12-03): takım × aile çalışma kılavuzları takım silme / taşıma akışında görünür ve taşınır.
 * Etki önizlemesi kılavuzları BİLGİ olarak listeler (silmeyi engellemez — takımla silinir); "Taşı" hedefe taşır, hedefte aynı
 * ailenin kılavuzu varsa HEDEFİNKİ KALIR (yazılmış metin ezilmez) ve kaynağınki sayılır. Gerçek tablolar (H2;
 * {@code TeamAdminHeartbeatTest} emsali).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class TeamAdminTeamGuideTest {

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
    @Autowired TeamGuideRepository guideRepo;

    TeamAdminService service;
    JdbcTemplate jdbc;
    Long a, b;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        service = new TeamAdminService(teamRepo, userRepo, inventoryRepo, contactRepo, groupRepo, alertRepo, httpRepo, portRepo,
                pingRepo, dnsRepo, keywordRepo, pageRepo, pageSpeedRepo, scriptedRepo, domainRepo);
        service.setJdbc(jdbc);
        service.setTeamGuideRepo(guideRepo);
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

    private TeamGuide guide(Long team, String family, String text) {
        TeamGuide g = new TeamGuide();
        g.setTeamId(team);
        g.setFamily(family);
        g.setGuide(text);
        g.setUpdatedAt("2026-12-03T08:00:00");
        g.setUpdatedBy("Ayşe Yılmaz");
        return guideRepo.saveAndFlush(g);
    }

    @Test
    @DisplayName("etki: kılavuzlar aile anahtarlarıyla listelenir; BİLGİ — takımı 'dolu' yapmaz (silmeyi engellemez)")
    void impactListsGuidesWithoutBlocking() {
        guide(a, "http", "HTTP alarmında önce yük dengeleyiciye bakın.");
        guide(a, "cert", "Sertifika yenilemesi için PKI ekibine yazın.");

        Map<String, Object> r = service.impact(a);
        @SuppressWarnings("unchecked")
        Map<String, Object> g = (Map<String, Object>) r.get("team_guides");
        assertThat(g).containsEntry("count", 2);
        assertThat(String.valueOf(g.get("items"))).isEqualTo(List.of("cert", "http").toString());
        assertThat(r.get("empty")).isEqualTo(true);
    }

    @Test
    @DisplayName("taşı: hedefte olmayan ailenin kılavuzu taşınır; aynı aile hedefte varsa HEDEFİNKİ KALIR, kaynağınki sayılır")
    void moveAllMovesGuidesTargetWinsOnClash() {
        TeamGuide http = guide(a, "http", "Kaynak HTTP metni");
        TeamGuide ping = guide(a, "ping", "Kaynak ping metni");
        TeamGuide targetHttp = guide(b, "http", "Hedefin kendi HTTP metni");

        Map<String, Integer> moved = service.moveAll(a, b);
        guideRepo.flush();

        assertThat(moved).containsEntry("team_guides", 1).containsEntry("team_guides_kept", 1);
        assertThat(jdbc.queryForObject("SELECT team_id FROM team_guides WHERE id = ?", Long.class, ping.getId())).isEqualTo(b);
        assertThat(jdbc.queryForObject("SELECT team_id FROM team_guides WHERE id = ?", Long.class, http.getId())).isEqualTo(a);
        assertThat(jdbc.queryForObject("SELECT guide FROM team_guides WHERE id = ?", String.class, targetHttp.getId()))
                .isEqualTo("Hedefin kendi HTTP metni");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team_guides WHERE team_id = ? AND family = 'http'", Long.class, b))
                .isEqualTo(1L);
    }
}
