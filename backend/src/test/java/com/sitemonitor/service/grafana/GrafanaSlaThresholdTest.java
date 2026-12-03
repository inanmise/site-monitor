package com.sitemonitor.service.grafana;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AvailabilityPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R1 (2026-12-03, rapor B4): Grafana erişilebilirlik / başarı panellerinin eşikleri kurum SLA hedefinden gelir (sabit
 * 0,95 / 0,99 değil) — yeşil = hedef, amber = hedefin 1 puan altı. SLA hedefi verilmeyen eski çağıran varsayılan 99,9'u alır.
 */
class GrafanaSlaThresholdTest {

    private static GrafanaDashboardOptions withTarget(double target) {
        return new GrafanaDashboardOptions("", "sitemonitor-overview", "https://sitemonitor.example.org", "", "now-24h", "1m", "tr",
                GrafanaDashboardGenerator.SECTIONS, true, "", 10, "20.233.1", target);
    }

    /** percentunit biriminde, kırmızı → amber → yeşil üç basamaklı eşiklerin (amber, yeşil) değerleri. */
    private static List<List<Double>> availSteps(JsonNode d) {
        List<List<Double>> out = new ArrayList<>();
        for (JsonNode p : GrafanaDashboardGeneratorTest.allPanels(d)) {
            JsonNode fc = p.path("fieldConfig");
            JsonNode def = fc.path("defaults");
            collect(def.path("unit").asString(""), def.path("thresholds"), out);
            for (JsonNode ov : fc.path("overrides")) {
                String unit = "";
                JsonNode th = null;
                for (JsonNode pr : ov.path("properties")) {
                    if ("unit".equals(pr.path("id").asString())) unit = pr.path("value").asString("");
                    if ("thresholds".equals(pr.path("id").asString())) th = pr.path("value");
                }
                if (th != null) collect(unit, th, out);
            }
        }
        return out;
    }

    private static void collect(String unit, JsonNode thresholds, List<List<Double>> out) {
        JsonNode steps = thresholds.path("steps");
        if (!"percentunit".equals(unit) || !steps.isArray() || steps.size() != 3) return;
        if (!"red".equals(steps.get(0).path("color").asString()) || !"green".equals(steps.get(2).path("color").asString())) return;
        out.add(List.of(steps.get(1).path("value").asDouble(), steps.get(2).path("value").asDouble()));
    }

    @Test
    @DisplayName("eşikler SLA hedefini izler: 99,9 → 0,989 / 0,999; 99,95 → 0,9895 / 0,9995; eski 0,95 / 0,99 kalmadı")
    void thresholdsFollowTarget() {
        List<List<Double>> d = availSteps(GrafanaDashboardGeneratorTest.tree(withTarget(99.9)));
        long n = d.stream().filter(s -> s.equals(List.of(0.989, 0.999))).count();
        // 24 sa başarı oranı, tablo E + F, en düşük erişilebilirlik, tür başına başarı = 5 panel / sütun
        assertThat(n).isGreaterThanOrEqualTo(5);
        assertThat(d).doesNotContain(List.of(0.95, 0.99));
        List<List<Double>> e = availSteps(GrafanaDashboardGeneratorTest.tree(withTarget(99.95)));
        assertThat(e.stream().filter(s -> s.equals(List.of(0.9895, 0.9995))).count()).isEqualTo(n);
        assertThat(e).doesNotContain(List.of(0.989, 0.999));
    }

    @Test
    @DisplayName("eski 12 argümanlı çağıran = varsayılan 99,9; bozuk hedef kırpılır; oran kararlı (0,9990000001 değil)")
    void defaultsAndRatio() {
        assertThat(GrafanaDashboardGeneratorTest.defaults().slaTarget()).isEqualTo(99.9);
        assertThat(withTarget(Double.NaN).slaTarget()).isEqualTo(99.9);
        assertThat(withTarget(150).slaTarget()).isEqualTo(100.0);
        assertThat(withTarget(-3).slaTarget()).isEqualTo(0.0);
        assertThat(GrafanaDashboardGenerator.slaRatio(99.9)).isEqualTo(0.999);
        assertThat(GrafanaDashboardGenerator.slaRatio(98.9)).isEqualTo(0.989);
        assertThat(GrafanaDashboardGenerator.slaRatio(100)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("kaydedilmiş ayarlar SLA hedefini uygulamanın ayarından okur (pano ekranlarla aynı hedef)")
    void settingsReadSlaTarget() {
        AppSettingsService s = mock(AppSettingsService.class);
        when(s.getString(anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(i -> i.getArgument(1));
        when(s.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(s.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(s.getDouble(anyString(), anyDouble())).thenAnswer(i -> i.getArgument(1));
        when(s.getDouble(eq(AvailabilityPolicy.SLA_TARGET_KEY), anyDouble())).thenReturn(99.5);
        assertThat(GrafanaDashboardSettings.current(s, "20.233.1").slaTarget()).isEqualTo(99.5);
    }
}
