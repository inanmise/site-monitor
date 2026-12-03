package com.sitemonitor.controller;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.DnsMonitor;
import com.sitemonitor.model.PortMonitor;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.service.AlertLiveContextService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * İ1 inceleme L1 (2026-12-03): alarm penceresinin {@code can_check} bayrağı "Şimdi kontrol et" tetik ucunun KENDİ kuralıdır —
 * {@code can_check == true} ⇒ tetik ucu 403 vermez. İki yarı da kaynaktan okunarak eşitlenir: (1) her ailenin
 * {@code POST /<tür>/{id}/check} ucunun izin kaynağı = {@link AlertLiveContextService#triggerPermission}; (2) etkin (envanter)
 * takımı kullanan uçlar = {@link AlertLiveContextService#DERIVED_TEAM_FAMILIES}, ve servisin etkin takım kuralı
 * {@code MonitoringController.effectiveTeamFrom} ile her durumda aynı sonucu verir.
 */
class AlertLiveTriggerGateTest {

    static final List<String> FAMILIES =
            List.of("http", "keyword", "ping", "port", "dns", "page", "pagespeed", "scripted", "dbquery", "domain");

    private static String monitoringSource() throws Exception {
        return Files.readString(Path.of("src/main/java/com/sitemonitor/controller/MonitoringController.java"), StandardCharsets.UTF_8);
    }

    /** {@code @PostMapping("/<fam>/{id}/check")} ile başlayan yöntem gövdesi (bir sonraki eşleme ek açıklamasına kadar). */
    private static String triggerBody(String src, String family) {
        String mark = "@PostMapping(\"/" + family + "/{id}/check\")";
        int at = src.indexOf(mark);
        assertThat(at).as("tetik ucu: " + family).isGreaterThanOrEqualTo(0);
        assertThat(src.indexOf(mark, at + 1)).as("tek tetik ucu: " + family).isNegative();
        int next = src.length();
        for (String m : List.of("@PostMapping(", "@GetMapping(", "@PutMapping(", "@DeleteMapping(")) {
            int n = src.indexOf(m, at + mark.length());
            if (n > 0 && n < next) next = n;
        }
        return src.substring(at, next);
    }

    @Test
    @DisplayName("her ailenin tetik ucunun izni = triggerPermission(aile) (sentetik monitoring.scripted, diğerleri monitoring.trigger)")
    void permissionMatchesTriggerEndpoint() throws Exception {
        String src = monitoringSource();
        Pattern req = Pattern.compile("permissionService\\.require\\(session, \"([a-z_.]+)\", \"execute\"\\)");
        for (String fam : FAMILIES) {
            assertThat(AlertLiveContextService.checkable(fam)).as(fam).isTrue();
            Matcher m = req.matcher(triggerBody(src, fam));
            assertThat(m.find()).as("izin satırı: " + fam).isTrue();
            assertThat(AlertLiveContextService.triggerPermission(fam)).as(fam).isEqualTo(m.group(1));
        }
    }

    @Test
    @DisplayName("etkin (envanter) takımı kullanan tetik uçları = DERIVED_TEAM_FAMILIES (Port, DNS)")
    void effectiveTeamFamiliesMatchTriggerEndpoints() throws Exception {
        String src = monitoringSource();
        for (String fam : FAMILIES) {
            boolean usesEffective = triggerBody(src, fam).contains("effectiveTeam(");
            assertThat(AlertLiveContextService.DERIVED_TEAM_FAMILIES.contains(fam)).as(fam).isEqualTo(usesEffective);
        }
    }

    @Test
    @DisplayName("servisin etkin takımı = MonitoringController.effectiveTeamFrom (bağımsız / türev, envanter takımı var / yok, anahtarsız)")
    void effectiveTeamRuleEqualsTriggerRule() {
        PortMonitorRepository ports = mock(PortMonitorRepository.class);
        DnsMonitorRepository dns = mock(DnsMonitorRepository.class);
        CertificateInventoryRepository inv = mock(CertificateInventoryRepository.class);
        AlertLiveContextService svc = new AlertLiveContextService();
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "portMonitorRepo", ports);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "dnsMonitorRepo", dns);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "inventoryRepo", inv);

        CertificateInventory withTeam = new CertificateInventory();
        withTeam.setTeamId(9L);
        CertificateInventory noTeam = new CertificateInventory();
        when(inv.findByDomain("inv-team.example.com")).thenReturn(Optional.of(withTeam));
        when(inv.findByDomain("inv-noteam.example.com")).thenReturn(Optional.of(noTeam));
        when(inv.findByDomain("no-inv.example.com")).thenReturn(Optional.empty());

        long id = 1;
        for (Boolean standalone : new Boolean[]{true, false, null}) {
            for (String key : new String[]{"inv-team.example.com", "inv-noteam.example.com", "no-inv.example.com", null}) {
                for (Long stored : new Long[]{5L, null}) {
                    CertificateInventory row = key == null ? null : inv.findByDomain(key).orElse(null);
                    Long expected = MonitoringController.effectiveTeamFrom(key, standalone, stored, row);

                    PortMonitor p = new PortMonitor();
                    p.setHost(key);
                    p.setStandalone(standalone);
                    p.setTeamId(stored);
                    when(ports.findById(id)).thenReturn(Optional.of(p));
                    assertThat(svc.effectiveTeam("port", id, stored)).as("port %s %s %s", standalone, key, stored).isEqualTo(expected);

                    DnsMonitor d = new DnsMonitor();
                    d.setDomain(key);
                    d.setStandalone(standalone);
                    d.setTeamId(stored);
                    when(dns.findById(id)).thenReturn(Optional.of(d));
                    assertThat(svc.effectiveTeam("dns", id, stored)).as("dns %s %s %s", standalone, key, stored).isEqualTo(expected);
                    id++;
                }
            }
        }
        // Diğer aileler satır takımı; okuma hatası satır takımı
        assertThat(svc.effectiveTeam("http", 1L, 5L)).isEqualTo(5L);
        when(ports.findById(999L)).thenThrow(new IllegalStateException("db"));
        assertThat(svc.effectiveTeam("port", 999L, 5L)).isEqualTo(5L);
    }
}
