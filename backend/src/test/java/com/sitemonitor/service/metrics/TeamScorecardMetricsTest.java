package com.sitemonitor.service.metrics;

import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.MonitorSparklineService;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.AvailabilitySample;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.Families;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.Owners;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.QualityScore;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.Row;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamDirectory;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamRef;
import com.sitemonitor.service.quality.DataQualityService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Takım karnesi ölçümleri (2026-12-10, R3 öneri 7): takım × tür erişilebilirliği (7 / 30 gün), son 7 günün MTTA / MTTR'ı ve
 * veri kalitesi puanı. Saf hesap (model) + aktarıcı turu: okunamayan kaynak ailesini düşürür ({@code source_up = 0}, sahte 0
 * yok); ölçümü / örneği / puanı olmayan takımın serisi yoktur.
 */
class TeamScorecardMetricsTest {

    static final TeamDirectory TEAMS = new TeamDirectory(Map.of(
            14L, new TeamRef(14L, "Dijital Kanallar", true),
            21L, new TeamRef(21L, "Uygulama Geliştirme", true)));

    static Map<String, Double> values(Families f, String name, String... keyLabels) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Row r : f.get(name)) {
            List<String> k = new ArrayList<>();
            for (String l : keyLabels) k.add(r.labels().get(l));
            out.put(String.join("|", k), r.value());
        }
        return out;
    }

    @Nested
    @DisplayName("model: takım erişilebilirliği")
    class Availability {

        @Test
        @DisplayName("kontrol ağırlıklı kesin oran; takımsız 'Takımsız' / 0; ölçümsüz dönem satır üretmez; başarısız sayı kontrolü aşamaz")
        void checkWeightedExactRatio() {
            Families f = new Families();
            MonitoringMetricsModel.teamAvailability(f, "http", List.of(
                    new AvailabilitySample(14L, 1000, 1, 4000, 2),
                    new AvailabilitySample(14L, 1000, 0, 4000, 0),
                    new AvailabilitySample(null, 10, 10, 40, 10),
                    new AvailabilitySample(21L, 0, 0, 500, 0),      // 7 günde ölçüm yok → yalnız 30 gün satırı
                    new AvailabilitySample(21L, 5, 99, 5, 99)),     // savunma: başarısız ≤ kontrol
                    TEAMS);
            Map<String, Double> v = values(f, MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "type", "window");
            assertThat(v.get("14|http|7d")).isCloseTo(1999d / 2000d, within(1e-12));
            assertThat(v.get("14|http|30d")).isCloseTo(7998d / 8000d, within(1e-12));
            assertThat(v.get("0|http|7d")).isEqualTo(0d);
            assertThat(v.get("0|http|30d")).isEqualTo(0.75d);
            assertThat(v.get("21|http|7d")).isEqualTo(0d);   // 5 kontrol, 5 başarısız (99 kırpıldı)
            assertThat(v.get("21|http|30d")).isCloseTo(500d / 505d, within(1e-12));
            for (Row r : f.get(MonitoringMetricNames.TEAM_AVAILABILITY)) {
                if ("0".equals(r.labels().get("team_id"))) assertThat(r.labels().get("team")).isEqualTo(MonitoringMetricsModel.NO_TEAM);
            }
        }

        @Test
        @DisplayName("bir başarısız kontrol 1,0 yazdırmaz (asla %100); hiç ölçüm yoksa satır yok (yok ≠ 0)")
        void neverFullWithFailureNoRowWithoutChecks() {
            Families f = new Families();
            MonitoringMetricsModel.teamAvailability(f, "ping", List.of(new AvailabilitySample(14L, 200_000, 1, 0, 0)), TEAMS);
            Map<String, Double> v = values(f, MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "window");
            assertThat(v.get("14|7d")).isLessThan(1d);
            assertThat(v).doesNotContainKey("14|30d");
            Families empty = new Families();
            MonitoringMetricsModel.teamAvailability(empty, "ping", List.of(new AvailabilitySample(14L, 0, 0, 0, 0)), TEAMS);
            assertThat(empty.get(MonitoringMetricNames.TEAM_AVAILABILITY)).isEmpty();
        }
    }

    @Nested
    @DisplayName("model: MTTA / MTTR")
    class Timings {

        static Object[] row(String domain, String type, String created, String resolvedAt, boolean resolved, Boolean silent,
                            boolean acked, String ackedAt, Long teamId, String ctx) {
            return new Object[]{domain, type, "CRITICAL", created, resolvedAt, resolved, silent, acked, ackedAt, teamId, ctx};
        }

        @Test
        @DisplayName("yönetici özeti tanımı: sessiz kapanış MTTR'a girmez; açılıştan önceki sahiplenme / kapanış sayılmaz; örneksiz takım yok")
        void executiveDefinition() {
            List<Object[]> rows = List.of(
                    // bağımsız izleme, damgalı takım 14 — 60 sn sahiplenme, 600 sn kurtarma
                    row("https://a.example.com", "HTTP_DOWN", "2026-12-09T10:00:00", "2026-12-09T10:10:00", true, false,
                            true, "2026-12-09T10:01:00", 14L, "{\"standalone\":true}"),
                    // 14: sessiz kapanış → MTTR'a girmez; sahiplenme 180 sn
                    row("https://b.example.com", "HTTP_DOWN", "2026-12-09T11:00:00", "2026-12-09T11:00:30", true, true,
                            true, "2026-12-09T11:03:00", 14L, "{\"standalone\":true}"),
                    // 14: kapanış açılıştan önce (bozuk satır) → sayılmaz; sahiplenme yok
                    row("https://c.example.com", "HTTP_DOWN", "2026-12-09T12:00:00", "2026-12-09T11:00:00", true, false,
                            false, null, 14L, "{\"standalone\":true}"),
                    // sahipsiz alarm (damga yok, envanterde yok) → Takımsız; yalnız kurtarma 120 sn
                    row("orphan.example.com", "ACCESSIBILITY", "2026-12-09T13:00:00", "2026-12-09T13:02:00", true, null,
                            false, null, null, null));
            Families f = new Families();
            MonitoringMetricsModel.alertTimings(f, rows, Map.of(), TEAMS, "7d");
            Map<String, Double> mtta = values(f, MonitoringMetricNames.ALERTS_MTTA, "team_id", "window");
            Map<String, Double> mttr = values(f, MonitoringMetricNames.ALERTS_MTTR, "team_id", "window");
            assertThat(mtta.get("14|7d")).isEqualTo(120d);       // (60 + 180) / 2
            assertThat(mttr.get("14|7d")).isEqualTo(600d);       // yalnız gerçek kurtarma
            assertThat(mtta).doesNotContainKey("0|7d");          // sahiplenilmiş örnek yok → seri yok (0 değil)
            assertThat(mttr.get("0|7d")).isEqualTo(120d);
            assertThat(mttr).doesNotContainKey("21|7d");
        }

        @Test
        @DisplayName("sahiplik AlertOwnership: envanter gibi yönlenen alarm SY ve UG takımında birer kez sayılır")
        void inventoryOwnersCountOnceEach() {
            List<Object[]> rows = List.<Object[]>of(row("api.example.com", "ACCESSIBILITY", "2026-12-09T10:00:00",
                    "2026-12-09T10:05:00", true, false, true, "2026-12-09T10:00:30", null, null));
            Families f = new Families();
            MonitoringMetricsModel.alertTimings(f, rows, Map.of("api.example.com", new Owners(14L, 21L)), TEAMS, "7d");
            Map<String, Double> mttr = values(f, MonitoringMetricNames.ALERTS_MTTR, "team_id");
            assertThat(mttr).containsEntry("14", 300d).containsEntry("21", 300d).hasSize(2);
            assertThat(values(f, MonitoringMetricNames.ALERTS_MTTA, "team_id")).containsEntry("14", 30d).containsEntry("21", 30d);
        }
    }

    @Nested
    @DisplayName("model: veri kalitesi")
    class Quality {

        @Test
        @DisplayName("puanlanamayan takım satır üretmez; ad takım dizininden, dizinde yoksa özetin adı")
        void scores() {
            Families f = new Families();
            MonitoringMetricsModel.dataQuality(f, List.of(new QualityScore(14L, "eski ad", 87), new QualityScore(21L, "x", null),
                    new QualityScore(33L, "Arşiv Ekibi", 40)), TEAMS);
            Map<String, Double> v = values(f, MonitoringMetricNames.DATA_QUALITY_SCORE, "team_id", "team");
            assertThat(v).containsEntry("14|Dijital Kanallar", 87d).containsEntry("33|Arşiv Ekibi", 40d).hasSize(2);
        }
    }

    @Nested
    @DisplayName("aktarıcı turu")
    class Exporter {

        SimpleMeterRegistry registry;
        MonitoringMetricsExporter exporter;
        AlertEventRepository alerts;
        MonitorSparklineService sparklines;
        DataQualityService quality;

        @BeforeEach
        void setUp() {
            registry = new SimpleMeterRegistry();
            AppSettingsService settings = mock(AppSettingsService.class);
            when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
            when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
            exporter = new MonitoringMetricsExporter(registry, settings);
            exporter.setClock(() -> Instant.parse("2026-12-10T08:00:00Z"));
            TeamRepository teams = mock(TeamRepository.class);
            Team t = new Team(); t.setId(14L); t.setName("Dijital Kanallar"); t.setActive(true);
            when(teams.findAll()).thenReturn(List.of(t));
            CertificateInventoryRepository inventory = mock(CertificateInventoryRepository.class);
            when(inventory.findDomainOwners()).thenReturn(List.<Object[]>of(new Object[]{"api.example.com", 14L, null}));
            alerts = mock(AlertEventRepository.class);
            when(alerts.findExecutiveRows(anyString(), anyString())).thenReturn(List.<Object[]>of(new Object[]{
                    "api.example.com", "ACCESSIBILITY", "HIGH", "2026-12-09T10:00:00", "2026-12-09T10:10:00", true, false,
                    true, "2026-12-09T10:02:00", null, null}));
            sparklines = mock(MonitorSparklineService.class);
            when(sparklines.monitorRefs("http")).thenReturn(Map.of(
                    1L, new MonitorSparklineService.MonitorRef(14L, "Ana sayfa", true),
                    2L, new MonitorSparklineService.MonitorRef(null, "Sahipsiz", true)));
            when(sparklines.availabilityAll("http", 30)).thenReturn(Map.of(
                    1L, avail(4000, 4, 1000, 1),
                    2L, avail(100, 0, 0, 0),
                    3L, avail(50, 50, 50, 50)));                // silinmiş izleme (ref yok) → sayılmaz
            quality = mock(DataQualityService.class);
            when(quality.digest()).thenReturn(new DataQualityService.Digest(Instant.EPOCH, 80, "GOOD", 2,
                    List.of(new DataQualityService.TeamScore(14L, "Dijital Kanallar", 92, "GOOD", 1)), List.of(), List.of()));
            exporter.setTeamRepo(teams);
            exporter.setInventoryRepo(inventory);
            exporter.setAlertRepo(alerts);
            exporter.setSparklines(sparklines);
            exporter.setDataQuality(quality);
        }

        Map<String, Object> avail(int n30, int fail30, int n7, int fail7) {
            Map<String, Object> m = new HashMap<>();
            m.put("n", n30);
            m.put("fail", fail30);
            m.put("windows", List.of(Map.of("days", 1, "n", 0, "fail", 0), Map.of("days", 7, "n", n7, "fail", fail7),
                    Map.of("days", 30, "n", n30, "fail", fail30)));
            return m;
        }

        double gauge(String name, String... tags) {
            Gauge g = registry.find(name).tags(tags).gauge();
            assertThat(g).as("gauge yok: " + name + " " + String.join(",", tags)).isNotNull();
            return g.value();
        }

        boolean exists(String name, String... tags) {
            return registry.find(name).tags(tags).gauge() != null;
        }

        @Test
        @DisplayName("üç aile yayılır; kaynaklar 1; ortak SLA önbelleği (30 gün) okunur; alarm penceresi son 7 gün")
        void exportsFamilies() {
            exporter.refresh();
            assertThat(gauge(MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "14", "type", "http", "window", "30d"))
                    .isCloseTo(3996d / 4000d, within(1e-12));
            assertThat(gauge(MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "14", "type", "http", "window", "7d"))
                    .isCloseTo(999d / 1000d, within(1e-12));
            assertThat(gauge(MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "0", "type", "http", "window", "30d")).isEqualTo(1d);
            assertThat(exists(MonitoringMetricNames.TEAM_AVAILABILITY, "team_id", "0", "type", "http", "window", "7d"))
                    .as("7 günde ölçüm yok → seri yok").isFalse();
            assertThat(gauge(MonitoringMetricNames.ALERTS_MTTA, "team_id", "14", "window", "7d")).isEqualTo(120d);
            assertThat(gauge(MonitoringMetricNames.ALERTS_MTTR, "team_id", "14", "window", "7d")).isEqualTo(600d);
            assertThat(gauge(MonitoringMetricNames.DATA_QUALITY_SCORE, "team_id", "14")).isEqualTo(92d);
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "team_availability:http")).isEqualTo(1);
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "alert_timings")).isEqualTo(1);
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "data_quality")).isEqualTo(1);
            verify(sparklines).availabilityAll("http", 30);
            verify(sparklines, never()).availabilityAll(eq("http"), intThat(d -> d != 30));
            verify(sparklines, never()).availabilityAll(eq("heartbeat"), anyInt());   // nabız erişilebilirlik ölçüsü değil
            verify(alerts).findExecutiveRows("2026-12-03T08:00:00", "2026-12-10T08:01:00");
        }

        @Test
        @DisplayName("okunamayan kaynak: yalnız kendi ailesi düşer (sahte 0 yok), source_up = 0; diğerleri yayılmaya devam eder")
        void failedSourceDropsOnlyItsFamily() {
            exporter.refresh();
            assertThat(exists(MonitoringMetricNames.TEAM_AVAILABILITY, "type", "http")).isTrue();
            when(sparklines.availabilityAll("http", 30)).thenThrow(new RuntimeException("db down"));
            when(alerts.findExecutiveRows(anyString(), anyString())).thenThrow(new RuntimeException("db down"));
            when(quality.digest()).thenThrow(new IllegalStateException("required input unreadable"));
            exporter.refresh();
            assertThat(exists(MonitoringMetricNames.TEAM_AVAILABILITY, "type", "http")).as("erişilebilirlik sahte 0 değil, yok").isFalse();
            assertThat(exists(MonitoringMetricNames.ALERTS_MTTA)).isFalse();
            assertThat(exists(MonitoringMetricNames.ALERTS_MTTR)).isFalse();
            assertThat(exists(MonitoringMetricNames.DATA_QUALITY_SCORE)).isFalse();
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "team_availability:http")).isEqualTo(0);
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "alert_timings")).isEqualTo(0);
            assertThat(gauge(MonitoringMetricNames.EXPORTER_SOURCE, "source", "data_quality")).isEqualTo(0);
            assertThat(gauge(MonitoringMetricNames.TEAMS, "team_id", "14")).as("diğer aileler sürer").isEqualTo(1);
        }

        @Test
        @DisplayName("servis yoksa (bean yok) aile ve kaynak satırı da yok")
        void noBeansNoRows() {
            SimpleMeterRegistry r = new SimpleMeterRegistry();
            AppSettingsService settings = mock(AppSettingsService.class);
            when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
            when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
            MonitoringMetricsExporter bare = new MonitoringMetricsExporter(r, settings);
            bare.refresh();
            assertThat(r.find(MonitoringMetricNames.TEAM_AVAILABILITY).gauge()).isNull();
            assertThat(r.find(MonitoringMetricNames.EXPORTER_SOURCE).tag("source", "data_quality").gauge()).isNull();
            assertThat(r.find(MonitoringMetricNames.EXPORTER_SOURCE).tag("source", "alert_timings").gauge()).isNull();
        }
    }
}
