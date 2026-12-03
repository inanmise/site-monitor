package com.sitemonitor.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Komut paletinin ek kaynakları (2026-12-03, D1 "tek giriş noktası"): alarm numarası, bakım penceresi, kanal — her biri
 * kendi kapsamıyla, kapsam LIMIT'ten ÖNCE SQL'de (gerçek SQL, H2 PostgreSQL kipi).
 */
class GlobalSearchExtrasTest {

    JdbcTemplate jdbc;
    GlobalSearchService svc;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:searchextras;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        jdbc = new JdbcTemplate(ds);
        for (String t : List.of("certificate_inventory", "teams", "alert_events", "maintenance_windows", "tech_error_channels"))
            jdbc.update("DROP TABLE IF EXISTS " + t);
        jdbc.update("CREATE TABLE teams(id BIGINT, name VARCHAR(100))");
        jdbc.update("CREATE TABLE certificate_inventory(domain VARCHAR(253), team_id BIGINT, ug_team_id BIGINT, owner VARCHAR(200), description VARCHAR(500), active BOOLEAN, group_name VARCHAR(100), tags VARCHAR(500), tier INTEGER)");
        jdbc.update("CREATE TABLE alert_events(id BIGINT, domain VARCHAR(253), alert_type VARCHAR(60), alert_level VARCHAR(20), resolved BOOLEAN, acknowledged BOOLEAN, team_id BIGINT, created_at VARCHAR(30))");
        jdbc.update("CREATE TABLE maintenance_windows(id BIGINT, name VARCHAR(200), team_id BIGINT, all_monitors BOOLEAN, active BOOLEAN, start_at VARCHAR(30), recurrence VARCHAR(20))");
        jdbc.update("CREATE TABLE tech_error_channels(id BIGINT, name VARCHAR(120), team_id BIGINT, active BOOLEAN)");
        jdbc.update("INSERT INTO teams VALUES (1, 'Takım A'), (2, 'Takım B'), (3, 'Takım UG')");
        jdbc.update("INSERT INTO certificate_inventory VALUES ('cert.example.com', 2, 3, NULL, NULL, TRUE, NULL, NULL, 1)");
        jdbc.update("INSERT INTO alert_events VALUES "
                + "(4812, 'shop.example.com', 'ACCESSIBILITY', 'CRITICAL', FALSE, FALSE, 1, '2026-12-01T10:00:00'),"
                + "(4813, 'b.example.com', 'PING_DOWN', 'HIGH', FALSE, FALSE, 2, '2026-12-01T10:00:00'),"
                + "(4814, 'cert.example.com', 'EXPIRY', 'WARNING', TRUE, FALSE, NULL, '2026-12-01T10:00:00')");
        jdbc.update("INSERT INTO maintenance_windows VALUES "
                + "(1, 'Gece yaması A', 1, FALSE, TRUE, '2026-12-05T01:00:00', 'NONE'),"
                + "(2, 'Gece yaması B', 2, FALSE, TRUE, '2026-12-06T01:00:00', 'NONE'),"
                + "(3, 'Gece yaması herkes', 2, TRUE, TRUE, '2026-12-07T01:00:00', 'WEEKLY'),"
                + "(4, 'Gece yaması eski', NULL, FALSE, FALSE, '2026-01-07T01:00:00', 'NONE')");
        jdbc.update("INSERT INTO tech_error_channels VALUES (10, 'Mobil Kanal', 1, TRUE), (11, 'Mobil İnternet', 2, TRUE), (12, 'Mobil Eski', 1, FALSE)");
        svc = new GlobalSearchService(jdbc);
    }

    private static GlobalSearchService.Extras alarms(List<Long> teams) {
        return new GlobalSearchService.Extras(teams, true, null, false, null, false);
    }

    private List<String> ids(List<GlobalSearchService.Hit> hits, String kind) {
        return hits.stream().filter(h -> kind.equals(h.kind())).map(GlobalSearchService.Hit::id).toList();
    }

    @Test
    @DisplayName("alarm numarası biçimleri: #4812, 4812, alarm 4812, alert #4812; metin → null")
    void alarmIdForms() {
        assertThat(GlobalSearchService.alarmIdOf("#4812")).isEqualTo(4812L);
        assertThat(GlobalSearchService.alarmIdOf("4812")).isEqualTo(4812L);
        assertThat(GlobalSearchService.alarmIdOf("Alarm 4812")).isEqualTo(4812L);
        assertThat(GlobalSearchService.alarmIdOf("alert #4812")).isEqualTo(4812L);
        assertThat(GlobalSearchService.alarmIdOf("alarm")).isNull();
        assertThat(GlobalSearchService.alarmIdOf("48a12")).isNull();
        assertThat(GlobalSearchService.alarmIdOf("1234567890123456789")).isNull();
        assertThat(GlobalSearchService.alarmIdOf(null)).isNull();
    }

    @Test
    @DisplayName("alarm numarası: damgalı takım ya da envanter SY / UG kapsamda olmalı; tümü (null) her alarmı bulur; boş küme hiçbiri")
    void alarmScope() {
        assertThat(ids(svc.search("#4812", t -> true, null, alarms(List.of(1L))), "alarm")).containsExactly("4812");
        assertThat(ids(svc.search("#4813", t -> true, null, alarms(List.of(1L))), "alarm")).isEmpty();          // başka takım
        assertThat(ids(svc.search("4814", t -> true, null, alarms(List.of(3L))), "alarm")).containsExactly("4814"); // UG envanteri
        assertThat(ids(svc.search("4814", t -> true, null, alarms(List.of(1L))), "alarm")).isEmpty();
        assertThat(ids(svc.search("alarm 4813", t -> true, null, alarms(null)), "alarm")).containsExactly("4813");
        assertThat(ids(svc.search("#4812", t -> true, null, alarms(List.of())), "alarm")).isEmpty();
        // İzin yoksa (alarms=false) aranmaz
        assertThat(ids(svc.search("#4812", t -> true, null, GlobalSearchService.Extras.NONE), "alarm")).isEmpty();
        GlobalSearchService.Hit hit = svc.search("#4812", t -> true, null, alarms(null)).stream()
                .filter(h -> "alarm".equals(h.kind())).findFirst().orElseThrow();
        assertThat(hit.tab()).isEqualTo("alerthistory");
        assertThat(hit.params()).containsOnlyKeys("alert").containsEntry("alert", "4812");   // meta gezinme parametresi DEĞİL
        assertThat(hit.meta()).containsEntry("alert_type", "ACCESSIBILITY").containsEntry("level", "CRITICAL").containsEntry("resolved", false);
        assertThat(hit.label()).isEqualTo("shop.example.com");
    }

    @Test
    @DisplayName("bakım penceresi: kendi takımı + 'tüm izlemeler' + takımsız görünür; başka takımın penceresi görünmez")
    void maintenanceScope() {
        var ext = new GlobalSearchService.Extras(null, false, List.of(1L), true, null, false);
        assertThat(ids(svc.search("yaması", t -> true, null, ext), "maintenance")).containsExactlyInAnyOrder("1", "3", "4");
        var noTeams = new GlobalSearchService.Extras(null, false, List.of(), true, null, false);
        assertThat(ids(svc.search("yaması", t -> true, null, noTeams), "maintenance")).containsExactlyInAnyOrder("3", "4");
        var all = new GlobalSearchService.Extras(null, false, null, true, null, false);
        assertThat(ids(svc.search("yaması", t -> true, null, all), "maintenance")).containsExactly("3", "2", "1", "4");   // en yeni başlangıç önce
        GlobalSearchService.Hit h = svc.search("yaması a", t -> true, null, all).stream()
                .filter(x -> "maintenance".equals(x.kind())).findFirst().orElseThrow();
        assertThat(h.tab()).isEqualTo("maintenance");
        assertThat(h.params()).containsEntry("window", "1");
        assertThat(h.teamName()).isEqualTo("Takım A");
        // tek harf aranmaz; joker karakter kaçışlı
        assertThat(ids(svc.search("g", t -> true, null, all), "maintenance")).isEmpty();
        assertThat(ids(svc.search("%%", t -> true, null, all), "maintenance")).isEmpty();
    }

    @Test
    @DisplayName("kanal: yalnız kapsamdaki takımın kanalları (pasif kanal sona); boş küme hiçbiri; kapsam LIMIT'ten önce")
    void channelScope() {
        var mine = new GlobalSearchService.Extras(null, false, null, false, List.of(1L), true);
        assertThat(ids(svc.search("mobil", t -> true, null, mine), "channel")).containsExactly("10", "12");
        var none = new GlobalSearchService.Extras(null, false, null, false, List.of(), true);
        assertThat(ids(svc.search("mobil", t -> true, null, none), "channel")).isEmpty();
        var all = new GlobalSearchService.Extras(null, false, null, false, null, true);
        List<String> allIds = ids(svc.search("mobil", t -> true, null, all), "channel");
        assertThat(allIds).containsExactlyInAnyOrder("10", "11", "12");
        assertThat(allIds.get(2)).isEqualTo("12");   // pasif kanal sona
        GlobalSearchService.Hit h = svc.search("mobil kanal", t -> true, null, all).stream()
                .filter(x -> "channel".equals(x.kind())).findFirst().orElseThrow();
        assertThat(h.tab()).isEqualTo("channelreports");
        assertThat(h.params()).containsEntry("te_view", "channel").containsEntry("te_ch", "10");
    }

    @Test
    @DisplayName("kapsam LIMIT'ten önce: başka takımın 10 eşleşmesi kendi tek eşleşmeni sayfa dışına itmez")
    void scopeBeforeLimit() {
        for (int i = 0; i < 10; i++) jdbc.update("INSERT INTO tech_error_channels VALUES (?, ?, 2, TRUE)", 100 + i, "Aaa mobil " + i);
        jdbc.update("INSERT INTO tech_error_channels VALUES (200, 'Zzz mobil benim', 3, TRUE)");
        var mine = new GlobalSearchService.Extras(null, false, null, false, List.of(3L), true);
        assertThat(ids(svc.search("mobil", t -> true, null, mine), "channel")).containsExactly("200");
        for (int i = 0; i < 10; i++)
            jdbc.update("INSERT INTO maintenance_windows VALUES (?, ?, 2, FALSE, TRUE, '2026-12-31T01:00:00', 'NONE')", 300 + i, "Bakım yaması " + i);
        var mw = new GlobalSearchService.Extras(null, false, List.of(1L), true, null, false);
        assertThat(ids(svc.search("yaması", t -> true, null, mw), "maintenance")).containsExactly("3", "1", "4");
    }
}
