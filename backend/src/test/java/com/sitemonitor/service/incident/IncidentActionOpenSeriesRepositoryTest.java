package com.sitemonitor.service.incident;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.IncidentActionItem;
import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.IncidentActionItemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.repository.TeamRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Açık aksiyon serisi (2026-12-24) — H2 entegrasyonu: dar izdüşüm (16 kolon) okuma süzgecini ve kapsam parçasını
 * gerçek veritabanında uygular; servis sabit sayıda deyimle (aksiyon + takım + kişi müdürlüğü + üye dağılımı) okur,
 * bellek ikinci çağrıda veritabanına inmez. {@code NOT_SUPPORTED}: sorgular test işlemine sarılmaz. Adlar sahte.
 */
@DataJpaTest
@Import(IncidentActionOpenSeriesService.class)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class IncidentActionOpenSeriesRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-24T09:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    @Autowired IncidentActionOpenSeriesService service;
    @Autowired IncidentActionItemRepository actions;
    @Autowired IncidentRecordRepository incidents;
    @Autowired TeamRepository teams;
    @Autowired AppUserRepository users;
    @Autowired EntityManagerFactory emf;

    Team t1, t2, t3;
    long a1, a2, a3, a4, a5, a6, a7, a8, a9;

    @BeforeEach
    void seed() {
        actions.deleteAll();
        incidents.deleteAll();
        teams.deleteAll();
        users.deleteAll();
        service.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        service.invalidate();

        AppUser manager = user("OSR-MGR", 10L, "Dijital Kanallar Müdürlüğü", true, null);
        AppUser leader = user("OSR-LDR", null, "  Kurumsal Bankacılık Müdürlüğü ", true, null);
        t1 = team("Bireysel Kanallar Geliştirme ve Destek Takımı", manager.getId(), null);
        t2 = team("Kurumsal Kanallar", null, leader.getId());
        t3 = team("Ödeme Sistemleri", null, null);
        user("OSR-M1", 30L, "Ödeme Müdürlüğü", true, t3.getId());
        user("OSR-M2", 30L, "Ödeme Müdürlüğü", true, t3.getId());
        user("OSR-M3", null, "Başka Müdürlük", true, t3.getId());
        for (int i = 0; i < 3; i++) user("OSR-P" + i, null, "Pasif Müdürlük", false, t3.getId());   // pasif sayılmaz

        IncidentRecord i1 = incident("Mobil şube giriş hatası", t1.getId(), t1.getId());
        IncidentRecord i2 = incident("Kurumsal ödeme gecikmesi", t2.getId(), t2.getId());
        IncidentRecord i3 = incident("Kart ödemesi reddi", t3.getId(), t3.getId());
        IncidentRecord i4 = incident("Takımsız kayıt", null, t2.getId());

        a1 = action(i1, "OPEN", daysAgo(90), null, daysAgo(90));
        a2 = action(i2, "IN_PROGRESS", daysAgo(60), null, daysAgo(10));
        a3 = action(i3, "OPEN", daysAgo(55), null, daysAgo(55));
        a4 = action(i1, "DONE", daysAgo(20), daysAgo(5), daysAgo(5));
        a5 = action(i1, "DONE", "2026-01-01T10:00:00", "2026-02-01T10:00:00", "2026-02-01T10:00:00");   // okunmaz
        a6 = action(i2, "CANCELLED", daysAgo(30), null, daysAgo(10));                                    // tahmini bitiş
        a7 = action(i2, "CANCELLED", "2026-01-05T10:00:00", "2026-01-06T10:00:00", "2026-01-06T10:00:00"); // okunmaz
        a8 = action(i3, "DONE", "2026-03-01T10:00:00", "2026-03-05T10:00:00", daysAgo(3));               // eski kapanış, yeni düzenleme
        a9 = action(i4, "OPEN", daysAgo(2), null, daysAgo(2));
    }

    private static String daysAgo(int age) {
        return TODAY.minusDays(age) + "T06:00:00";
    }

    private AppUser user(String username, Long mudurlukId, String mudurlukName, boolean active, Long teamId) {
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setSystemRole("USER");
        u.setActive(active);
        u.setDisplayName("Kişi " + username + " (Dijital Kanallar / Uzman)");
        u.setMudurlukId(mudurlukId);
        u.setMudurlukName(mudurlukName);
        u.setTeamId(teamId);
        return users.save(u);
    }

    private Team team(String name, Long managerId, Long leaderId) {
        Team t = new Team();
        t.setName(name);
        t.setManagerId(managerId);
        t.setLeaderId(leaderId);
        return teams.save(t);
    }

    private IncidentRecord incident(String title, Long teamId, Long createdByTeamId) {
        IncidentRecord r = new IncidentRecord();
        r.setTitle(title);
        r.setSeverity("HIGH");
        r.setStatus("RESOLVED");
        r.setCategory("APPLICATION");
        r.setOccurredAt("2026-09-15T08:00:00");
        r.setTeamId(teamId);
        r.setTeamName(teamId == null ? null : "Kayıttaki ad " + teamId);
        r.setCreatedByTeamId(createdByTeamId);
        r.setDescription("GİZLİ ayrıntı");
        return incidents.save(r);
    }

    private long action(IncidentRecord inc, String status, String created, String completed, String updated) {
        IncidentActionItem a = new IncidentActionItem();
        a.setIncidentId(inc.getId());
        a.setTitle("Aksiyon " + status + " " + created);
        a.setDescription("GİZLİ açıklama");
        a.setKind("PREVENT");
        a.setPriority("HIGH");
        a.setStatus(status);
        a.setOwnerName("Ayşe Yılmaz (Dijital Kanallar Geliştirme / Kıdemli Uzman)");
        a.setDueDate("2026-12-01");
        a.setCreatedAt(created);
        a.setCompletedAt(completed);
        a.setUpdatedAt(updated);
        return actions.save(a).getId();
    }

    private String since() {
        return IncidentActionOpenSeriesService.sinceOf(3, NOW);
    }

    @Test
    @DisplayName("izdüşüm: açıklar + pencerede kapananlar + kapanışı yazılmamış ama pencerede güncellenenler; 16 kolon, önce açıklar (yeni önce), sonra kapananlar")
    void projectionReadFilter() {
        List<Object[]> rows = actions.openSeriesRows(false, List.of(-1L), since(), PageRequest.of(0, 100));
        assertThat(rows).extracting(r -> ((Number) r[0]).longValue()).containsExactly(a9, a3, a2, a1, a8, a6, a4);
        Object[] r1 = rows.get(3);
        assertThat(r1).hasSize(16);
        assertThat(r1[1]).isEqualTo("Aksiyon OPEN " + daysAgo(90));
        assertThat(r1[2]).isEqualTo("OPEN");
        assertThat(r1[5]).isEqualTo("Ayşe Yılmaz (Dijital Kanallar Geliştirme / Kıdemli Uzman)");
        assertThat(r1[6]).isEqualTo("2026-12-01");
        assertThat(r1[7]).isEqualTo(daysAgo(90));
        assertThat(r1[11]).isEqualTo("Mobil şube giriş hatası");
        assertThat(r1[13]).isEqualTo(t1.getId());
        assertThat(r1[14]).isEqualTo("Kayıttaki ad " + t1.getId());
        assertThat(r1[15]).isEqualTo(t1.getId());
        assertThat(rows.stream().flatMap(r -> java.util.Arrays.stream(r)).map(String::valueOf))
                .noneMatch(v -> v.contains("GİZLİ"));
        // sınır çağıranın Pageable'ında — sınırda düşen satırlar kapananlardır, en eski açık madde (a1) asla düşmez
        assertThat(actions.openSeriesRows(false, List.of(-1L), since(), PageRequest.of(0, 2)))
                .extracting(r -> ((Number) r[0]).longValue()).containsExactly(a9, a3);
        assertThat(actions.openSeriesRows(false, List.of(-1L), since(), PageRequest.of(0, 4)))
                .extracting(r -> ((Number) r[0]).longValue()).containsExactly(a9, a3, a2, a1);
    }

    @Test
    @DisplayName("kapsam parçası: olayın takımı ya da giren takım; aksiyon sahibi istisnası yok")
    void projectionScope() {
        List<Object[]> rows = actions.openSeriesRows(true, List.of(t2.getId()), since(), PageRequest.of(0, 100));
        // açık maddeler önce (a9, a2), sonra kapanmış (a6) — sınır en eski kapanmışları düşürür
        assertThat(rows).extracting(r -> ((Number) r[0]).longValue()).containsExactly(a9, a2, a6);
        assertThat(actions.openSeriesRows(true, List.of(-1L), since(), PageRequest.of(0, 100))).isEmpty();
    }

    @Test
    @DisplayName("servis: sabit deyim sayısı, bellek ikinci çağrıda veritabanına inmez, fresh en çok 5 sn'lik belleği yeniler")
    void fixedStatementsAndMemo() {
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        Map<String, Object> res = service.series(3, 50, null, true, null, null, false);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(4);   // aksiyon + takım + kişi müdürlüğü + üye dağılımı
        assertThat(res.get("open_now")).isEqualTo(4);
        assertThat(res.get("estimated_end")).isEqualTo(1);
        assertThat(res.get("rows_read")).isEqualTo(7);

        stats.clear();
        service.series(3, 50, null, true, null, null, false);
        assertThat(stats.getPrepareStatementCount()).isZero();
        service.series(3, 30, "none", false, List.of(t1.getId()), (t, c) -> true, false);   // eşik / kapsam bellekte
        assertThat(stats.getPrepareStatementCount()).isZero();

        service.setClock(Clock.fixed(NOW.plusSeconds(6), ZoneOffset.UTC));
        service.series(3, 50, null, true, null, null, false);
        assertThat(stats.getPrepareStatementCount()).isZero();
        service.series(3, 50, null, true, null, null, true);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(4);
    }

    @Test
    @DisplayName("müdürlük: müdür → lider (kırpılmış ad) → aktif üyelerin en sık müdürlüğü; adlar takımlar tablosundan")
    @SuppressWarnings("unchecked")
    void directoratesFromDatabase() {
        Map<String, Object> res = service.series(3, 50, null, true, null, null, false);
        Map<String, Object> over = (Map<String, Object>) res.get("over");
        assertThat(over.get("count_total")).isEqualTo(3);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) over.get("by_directorate");
        assertThat(groups).extracting(g -> g.get("key"))
                .containsExactlyInAnyOrder("10", "Kurumsal Bankacılık Müdürlüğü", "30");
        Map<String, Object> pay = groups.stream().filter(g -> "30".equals(g.get("key"))).findFirst().orElseThrow();
        assertThat(pay.get("name")).isEqualTo("Ödeme Müdürlüğü");
        assertThat(pay.get("teams")).isEqualTo(List.of("Ödeme Sistemleri"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) over.get("items");
        assertThat(items).extracting(i -> i.get("action_id")).containsExactly(a1, a2, a3);
        assertThat(items.get(0).get("team_name")).isEqualTo("Bireysel Kanallar Geliştirme ve Destek Takımı");
        assertThat(items.get(0).get("directorate_name")).isEqualTo("Dijital Kanallar Müdürlüğü");
        assertThat(items.get(0).get("overdue")).isEqualTo(true);
        assertThat(over).doesNotContainKey("directorates_unreadable");
        assertThat(res).doesNotContainKey("team_names_unreadable");
    }
}
