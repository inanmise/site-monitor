package com.sitemonitor.service.metrics;

import com.sitemonitor.service.metrics.MonitoringMetricsModel.Families;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.RoutineTeam;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.Row;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamDirectory;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Nöbet rutini Grafana aileleri (paket D): bilinmeyen değer seri üretmez, okunan sorun sayısında sıfırlar dahil. */
class OnCallRoutineMetricsTest {

    static final TeamDirectory TEAMS = new TeamDirectory(Map.of(7L, new TeamRef(7L, "Dijital Kanallar", true)));

    @Test
    @DisplayName("oran yalnız biliniyorsa yazılır; sorunlar üç önemde sıfırlar dahil; tekrar eden takım bir kez")
    void familiesFollowUnknownRule() {
        Families f = new Families();
        MonitoringMetricsModel.oncallRoutines(f, List.of(
                new RoutineTeam(7L, "eski ad", 0.875, Map.of("HIGH", 2)),
                new RoutineTeam(7L, "kopya", 0.1, Map.of("LOW", 9)),
                new RoutineTeam(9L, "Rehberdeki olmayan", null, null),
                new RoutineTeam(0L, "geçersiz", 1.0, Map.of())), TEAMS);

        List<Row> ratio = f.get(MonitoringMetricNames.ONCALL_ROUTINE_COMPLETION);
        assertThat(ratio).hasSize(1);
        assertThat(ratio.get(0).value()).isEqualTo(0.875);
        assertThat(ratio.get(0).labels()).containsEntry("team", "Dijital Kanallar").containsEntry("window", "30d");

        Map<String, Double> problems = new LinkedHashMap<>();
        for (Row r : f.get(MonitoringMetricNames.ONCALL_ROUTINE_OPEN_PROBLEMS)) {
            problems.put(r.labels().get("team_id") + "|" + r.labels().get("severity"), r.value());
        }
        assertThat(problems).containsOnly(Map.entry("7|LOW", 0d), Map.entry("7|MEDIUM", 0d), Map.entry("7|HIGH", 2d));
    }
}
