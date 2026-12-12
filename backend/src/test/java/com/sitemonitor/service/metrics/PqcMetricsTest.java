package com.sitemonitor.service.metrics;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.crypto.PqcReadiness;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.Families;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamDirectory;
import com.sitemonitor.service.metrics.MonitoringMetricsModel.TeamRef;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Kuantum geçişi paket E — Grafana ölçüleri: takım × seviye (sıfırlar dahil, takımsız "Takımsız"/0) ve kalan gün. */
class PqcMetricsTest {

    private static CertificateDto cert(String domain, Long team, String level) {
        CertificateDto d = new CertificateDto();
        d.setDomain(domain);
        d.setTeamId(team);
        d.setPqcLevel(level);
        return d;
    }

    private static double value(Families f, String name, Map<String, String> labels) {
        return f.get(name).stream().filter(r -> r.labels().entrySet().containsAll(labels.entrySet()))
                .mapToDouble(MonitoringMetricsModel.Row::value).sum();
    }

    @Test
    @DisplayName("model: her görülen takım için bütün seviyeler (sıfır dahil); seviyesiz → UNKNOWN; takımsız 0; aynı alan adı bir kez")
    void model() {
        TeamDirectory teams = new TeamDirectory(Map.of(14L, new TeamRef(14L, "Dijital Kanallar", true)));
        Families f = new Families();
        MonitoringMetricsModel.pqc(f, List.of(
                cert("a.example.com", 14L, PqcReadiness.CRITICAL),
                cert("a.example.com", 14L, PqcReadiness.CRITICAL),
                cert("b.example.com", 14L, null),
                cert("c.example.com", 14L, "BILINMEYEN"),
                cert("d.example.com", null, PqcReadiness.READY)), teams, 93);
        assertThat(f.get(MonitoringMetricNames.PQC_CERTS)).hasSize(2 * PqcReadiness.LEVELS.size());
        assertThat(value(f, MonitoringMetricNames.PQC_CERTS, Map.of("team_id", "14", "level", "CRITICAL"))).isEqualTo(1);
        assertThat(value(f, MonitoringMetricNames.PQC_CERTS, Map.of("team_id", "14", "level", "UNKNOWN"))).isEqualTo(2);
        assertThat(value(f, MonitoringMetricNames.PQC_CERTS, Map.of("team_id", "14", "level", "READY"))).isZero();
        assertThat(value(f, MonitoringMetricNames.PQC_CERTS, Map.of("team_id", "0", "team", "Takımsız", "level", "READY"))).isEqualTo(1);
        assertThat(value(f, MonitoringMetricNames.PQC_CERTS, Map.of("team", "Dijital Kanallar", "level", "RISK"))).isZero();
        assertThat(value(f, MonitoringMetricNames.PQC_DAYS_LEFT, Map.of())).isEqualTo(93);

        Families after = new Families();
        MonitoringMetricsModel.pqc(after, List.of(), teams, -4);
        assertThat(after.get(MonitoringMetricNames.PQC_CERTS)).isEmpty();
        assertThat(value(after, MonitoringMetricNames.PQC_DAYS_LEFT, Map.of())).as("kural yürürlükte → 0").isZero();
    }

    @Test
    @DisplayName("paket G3: takım puanı yalnız kararlı sertifika varken; HNDL = açık + Gizli / Çok gizli (sıfır dahil)")
    void pqcTeamScoreAndHndl() {
        TeamDirectory teams = new TeamDirectory(Map.of(
                14L, new TeamRef(14L, "Dijital Kanallar", true),
                15L, new TeamRef(15L, "Ödeme Sistemleri", true)));
        CertificateDto secret = cert("a.example.com", 14L, PqcReadiness.RISK);
        secret.setPqcReasons(List.of("NO_PQ_KEX"));
        secret.setDataSensitivity("SECRET");
        CertificateDto unknownSens = cert("b.example.com", 14L, PqcReadiness.RISK);
        unknownSens.setPqcReasons(List.of("NO_TLS13"));
        CertificateDto ready = cert("c.example.com", 14L, PqcReadiness.READY);
        ready.setDataSensitivity("CONFIDENTIAL");
        CertificateDto onlyUnknown = cert("d.example.com", 15L, null);
        Families f = new Families();
        MonitoringMetricsModel.pqc(f, List.of(secret, unknownSens, ready, onlyUnknown), teams, 30);

        assertThat(value(f, MonitoringMetricNames.PQC_HNDL_AT_RISK, Map.of("team_id", "14"))).isEqualTo(1);
        assertThat(value(f, MonitoringMetricNames.PQC_HNDL_AT_RISK, Map.of("team_id", "15"))).as("sıfır dahil").isZero();
        assertThat(f.get(MonitoringMetricNames.PQC_HNDL_AT_RISK)).hasSize(2);
        assertThat(f.get(MonitoringMetricNames.PQC_TEAM_SCORE)).as("yalnız bilinmeyeni olan takımın puanı YOK (0 değil)")
                .extracting(r -> r.labels().get("team_id")).containsExactly("14");
        Integer expected = com.sitemonitor.service.crypto.PqcTeamScore.of(0, 2, 0, 1, 0).score();
        assertThat(value(f, MonitoringMetricNames.PQC_TEAM_SCORE, Map.of("team_id", "14"))).isEqualTo(expected.doubleValue());
    }

    @Test
    @DisplayName("liste ya da takım dizini yoksa aile hata verir (kaynak düşer, sahte 0 yok)")
    void familiesNeedInputs() {
        TeamDirectory teams = new TeamDirectory(Map.of());
        assertThatThrownBy(() -> MonitoringMetricsExporter.pqcFamilies(null, teams, Instant.EPOCH)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> MonitoringMetricsExporter.pqcFamilies(List.of(), null, Instant.EPOCH)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("aktarıcı: kaynak 'pqc' 1 iken seriler yayılır; sertifika okunamazsa seri yok ve source_up = 0")
    void exporterSourceUp() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        MonitoringMetricsExporter exporter = new MonitoringMetricsExporter(registry, settings);
        exporter.setClock(() -> Instant.parse("2026-12-12T08:00:00Z"));
        TeamRepository teamRepo = mock(TeamRepository.class);
        Team t = new Team(); t.setId(14L); t.setName("Dijital Kanallar"); t.setActive(true);
        when(teamRepo.findAll()).thenReturn(List.of(t));
        CertificateInventoryRepository inventory = mock(CertificateInventoryRepository.class);
        when(inventory.findDomainOwners()).thenReturn(List.<Object[]>of(new Object[]{"a.example.com", 14L, null}));
        CertificateService certs = mock(CertificateService.class);
        when(certs.getAllLatest()).thenReturn(List.of(cert("a.example.com", 14L, PqcReadiness.CRITICAL)));
        exporter.setTeamRepo(teamRepo);
        exporter.setInventoryRepo(inventory);
        exporter.setCertificateService(certs);

        exporter.refresh();
        Gauge crit = registry.find(MonitoringMetricNames.PQC_CERTS).tags("team_id", "14", "level", "CRITICAL").gauge();
        assertThat(crit).isNotNull();
        assertThat(crit.value()).isEqualTo(1);
        assertThat(registry.find(MonitoringMetricNames.PQC_DAYS_LEFT).gauge().value()).isEqualTo(93);
        assertThat(registry.find(MonitoringMetricNames.EXPORTER_SOURCE).tags("source", "pqc").gauge().value()).isEqualTo(1);

        when(certs.getAllLatest()).thenThrow(new IllegalStateException("db down"));
        exporter.refresh();
        assertThat(registry.find(MonitoringMetricNames.PQC_CERTS).gauge()).as("sahte 0 değil, yok").isNull();
        assertThat(registry.find(MonitoringMetricNames.PQC_DAYS_LEFT).gauge()).isNull();
        assertThat(registry.find(MonitoringMetricNames.EXPORTER_SOURCE).tags("source", "pqc").gauge().value()).isEqualTo(0);
    }
}
