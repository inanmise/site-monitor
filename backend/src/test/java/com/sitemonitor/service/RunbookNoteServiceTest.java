package com.sitemonitor.service;

import com.sitemonitor.model.MonitorGuide;
import com.sitemonitor.repository.MonitorGuideRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Alarm → rehber anahtarı ve gönderim başına TEK rehber sorgusu (2026-10-01). Anahtar, "Rehber &amp; Notlar"
 * sekmesinin yazdığı (monitor_type, target) ile birebir olmalı ({@code MonitorTargetTeams}): yanlış anahtar = not hiç
 * görünmez ama hiçbir test kırmızıya dönmez.
 */
class RunbookNoteServiceTest {

    @ParameterizedTest(name = "{0} → {2}")
    @CsvSource({
            "HTTP_DOWN,              https://a.example.com/,  HTTP,      https://a.example.com/",
            "HTTP_SLOW,              https://a.example.com/,  HTTP,      https://a.example.com/",
            "DOMAIN_EXPIRY,          https://a.example.com/,  HTTP,      https://a.example.com/",
            "KEYWORD,                https://k.example.com/,  KEYWORD,   https://k.example.com/",
            "KEYWORD_SSL,            https://k.example.com/,  KEYWORD,   https://k.example.com/",
            "PING_DOWN,              db.example.com,          PING,      db.example.com",
            "DNS_FAILURE,            example.com,             DNS,       example.com",
            "DNS_CHANGED,            example.com,             DNS,       example.com",
            "DOMAINMON_EXPIRY,       example.com,             DOMAIN,    example.com",
            "PAGE_INTEGRITY,         https://p.example.com/,  PAGE,      https://p.example.com/",
            "PAGESPEED_SLOW,         https://s.example.com/,  PAGESPEED, https://s.example.com/",
            "SCRIPTED_FAIL,          Ödeme akışı,             SCRIPTED,  Ödeme akışı",
            "HEARTBEAT_LATE,         Gece yedeği,             HEARTBEAT, Gece yedeği",
            "HEARTBEAT_FAIL,         Gece yedeği,             HEARTBEAT, Gece yedeği",
            "HEARTBEAT_OVERRUN,      Gece yedeği,             HEARTBEAT, Gece yedeği",
    })
    @DisplayName("keyFor: izleme türleri hedefin kendi anahtarına eşlenir")
    void keyFor_monitorFamilies(String alertType, String domain, String type, String target) {
        RunbookNoteService.GuideKey k = RunbookNoteService.keyFor(alertType, domain, Map.of());
        assertThat(k).isEqualTo(new RunbookNoteService.GuideKey(type, target));
    }

    @Test
    @DisplayName("keyFor: PORT = host:port (port bağlamdan); port yoksa/bozuksa anahtar yok")
    void keyFor_portUsesContextPort() {
        assertThat(RunbookNoteService.keyFor("PORT_DOWN", "db.example.com", Map.of("port", 5432)))
                .isEqualTo(new RunbookNoteService.GuideKey("PORT", "db.example.com:5432"));
        assertThat(RunbookNoteService.keyFor("PORT_SLOW", "db.example.com", Map.of("port", "443")))
                .isEqualTo(new RunbookNoteService.GuideKey("PORT", "db.example.com:443"));
        assertThat(RunbookNoteService.keyFor("PORT_DOWN", "db.example.com", Map.of())).isNull();
        assertThat(RunbookNoteService.keyFor("PORT_DOWN", "db.example.com", null)).isNull();
        assertThat(RunbookNoteService.keyFor("PORT_DOWN", "db.example.com", Map.of("port", "x1"))).isNull();
    }

    @Test
    @DisplayName("keyFor: sertifika ailesi (EXPIRY, ACCESSIBILITY…) ve eksik hedef → anahtar yok")
    void keyFor_certAndMissing() {
        for (String t : new String[]{"EXPIRY", "REVOKED", "CHAIN_BROKEN", "ACCESSIBILITY", "HOSTNAME_MISMATCH"}) {
            assertThat(RunbookNoteService.keyFor(t, "a.example.com", Map.of())).as(t).isNull();
        }
        assertThat(RunbookNoteService.keyFor(null, "a", Map.of())).isNull();
        assertThat(RunbookNoteService.keyFor("PING_DOWN", null, Map.of())).isNull();
        assertThat(RunbookNoteService.keyFor("PING_DOWN", "  ", Map.of())).isNull();
        assertThat(RunbookNoteService.keyFor("PING_DOWN", "h".repeat(501), Map.of())).isNull();
    }

    @Test
    @DisplayName("plainGuide: TEK sorgu; markdown düz metne çevrilir")
    void plainGuide_singleLookupAndPlainText() {
        MonitorGuideRepository repo = mock(MonitorGuideRepository.class);
        MonitorGuide g = new MonitorGuide();
        g.setGuide("## Adımlar\n**Servisi** yeniden başlat");
        when(repo.findByMonitorTypeAndTarget("PING", "db.example.com")).thenReturn(Optional.of(g));
        RunbookNoteService svc = new RunbookNoteService(repo);

        assertThat(svc.plainGuide("PING_DOWN", "db.example.com", Map.of())).isEqualTo("Adımlar\nServisi yeniden başlat");
        verify(repo, times(1)).findByMonitorTypeAndTarget(anyString(), anyString());
    }

    @Test
    @DisplayName("plainGuide: rehber yok / boş / yalnız biçim işareti / sertifika türü / sorgu hatası → null (bildirim notsuz)")
    void plainGuide_nullCases() {
        MonitorGuideRepository repo = mock(MonitorGuideRepository.class);
        RunbookNoteService svc = new RunbookNoteService(repo);
        when(repo.findByMonitorTypeAndTarget("PING", "none.example.com")).thenReturn(Optional.empty());
        MonitorGuide blank = new MonitorGuide();
        blank.setGuide("  \n **** \n");
        when(repo.findByMonitorTypeAndTarget("PING", "blank.example.com")).thenReturn(Optional.of(blank));
        when(repo.findByMonitorTypeAndTarget("PING", "boom.example.com")).thenThrow(new RuntimeException("db down"));

        assertThat(svc.plainGuide("PING_DOWN", "none.example.com", Map.of())).isNull();
        assertThat(svc.plainGuide("PING_DOWN", "blank.example.com", Map.of())).isNull();
        assertThat(svc.plainGuide("PING_DOWN", "boom.example.com", Map.of())).isNull();
        assertThat(svc.plainGuide("EXPIRY", "cert.example.com", Map.of())).isNull();
        verify(repo, never()).findByMonitorTypeAndTarget(eq("CERT"), anyString());
        verify(repo, times(3)).findByMonitorTypeAndTarget(anyString(), anyString());
    }

    private static com.sitemonitor.model.TeamGuide teamGuide(long team, String family, String text) {
        com.sitemonitor.model.TeamGuide g = new com.sitemonitor.model.TeamGuide();
        g.setTeamId(team);
        g.setFamily(family);
        g.setGuide(text);
        return g;
    }

    @Test
    @DisplayName("İ3 §13: öncelik izleme rehberi > takım × aile kılavuzu (SY önce, sonra UG) > yok; takımsız alarmda takım kılavuzu yok")
    void teamGuide_priority() {
        MonitorGuideRepository repo = mock(MonitorGuideRepository.class);
        com.sitemonitor.repository.TeamGuideRepository teams = mock(com.sitemonitor.repository.TeamGuideRepository.class);
        RunbookNoteService svc = new RunbookNoteService(repo);
        svc.setTeamGuideRepo(teams);
        MonitorGuide own = new MonitorGuide();
        own.setGuide("İzlemenin kendi adımı");
        when(repo.findByMonitorTypeAndTarget("PING", "own.example.com")).thenReturn(Optional.of(own));
        when(repo.findByMonitorTypeAndTarget("PING", "bare.example.com")).thenReturn(Optional.empty());
        when(teams.findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), eq("ping")))
                .thenReturn(List.of(teamGuide(8, "ping", "UG adımı"), teamGuide(7, "ping", "**SY** adımı")));

        // izleme rehberi varsa takım kılavuzu SORULMAZ
        assertThat(svc.plainGuide("PING_DOWN", "own.example.com", Map.of(), 7L, 8L)).isEqualTo("İzlemenin kendi adımı");
        verify(teams, never()).findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), anyString());
        // yoksa SY önce (sıra listedeki değil sahip sırası), markdown düz metne
        assertThat(svc.plainGuide("PING_DOWN", "bare.example.com", Map.of(), 7L, 8L)).isEqualTo("SY adımı");
        // SY'de yoksa UG
        assertThat(svc.plainGuide("PING_DOWN", "bare.example.com", Map.of(), 9L, 8L)).isEqualTo("UG adımı");
        // takımsız alarm → sorgu yok, not yok
        assertThat(svc.plainGuide("PING_DOWN", "bare.example.com", Map.of(), null, null)).isNull();
        verify(teams, times(2)).findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), anyString());
        // 3 argümanlı (eski) çağrı takım kılavuzuna hiç bakmaz
        assertThat(svc.plainGuide("PING_DOWN", "bare.example.com", Map.of())).isNull();
    }

    @Test
    @DisplayName("İ3 §13: sertifika ailesi (EXPIRY, ACCESSIBILITY) yalnız takım kılavuzundan alır; izleme rehberi sorgusu atılmaz")
    void teamGuide_certFamily() {
        MonitorGuideRepository repo = mock(MonitorGuideRepository.class);
        com.sitemonitor.repository.TeamGuideRepository teams = mock(com.sitemonitor.repository.TeamGuideRepository.class);
        RunbookNoteService svc = new RunbookNoteService(repo);
        svc.setTeamGuideRepo(teams);
        when(teams.findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), eq("cert")))
                .thenReturn(List.of(teamGuide(7, "cert", "Sertifikayı CA portalından yenile")));
        assertThat(svc.plainGuide("EXPIRY", "cert.example.com", Map.of(), 7L, null)).isEqualTo("Sertifikayı CA portalından yenile");
        assertThat(svc.plainGuide("ACCESSIBILITY", "cert.example.com", Map.of(), 7L, null)).isEqualTo("Sertifikayı CA portalından yenile");
        verify(repo, never()).findByMonitorTypeAndTarget(anyString(), anyString());
    }

    @Test
    @DisplayName("İ3 §13: takım kılavuzu yok / boş / okunamaz → null (bildirim bugünküyle aynı); depo yoksa hiç sorulmaz")
    void teamGuide_nullCases() {
        MonitorGuideRepository repo = mock(MonitorGuideRepository.class);
        com.sitemonitor.repository.TeamGuideRepository teams = mock(com.sitemonitor.repository.TeamGuideRepository.class);
        when(repo.findByMonitorTypeAndTarget(anyString(), anyString())).thenReturn(Optional.empty());
        RunbookNoteService noRepo = new RunbookNoteService(repo);
        assertThat(noRepo.plainGuide("PING_DOWN", "x.example.com", Map.of(), 7L, null)).isNull();

        RunbookNoteService svc = new RunbookNoteService(repo);
        svc.setTeamGuideRepo(teams);
        when(teams.findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), eq("ping"))).thenReturn(List.of());
        assertThat(svc.plainGuide("PING_DOWN", "x.example.com", Map.of(), 7L, null)).isNull();
        when(teams.findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), eq("dns")))
                .thenReturn(List.of(teamGuide(7, "dns", "  \n **** ")));
        assertThat(svc.plainGuide("DNS_FAILURE", "example.com", Map.of(), 7L, null)).isNull();
        when(teams.findByTeamIdInAndFamily(org.mockito.ArgumentMatchers.anyCollection(), eq("http")))
                .thenThrow(new RuntimeException("db down"));
        assertThat(svc.plainGuide("HTTP_DOWN", "https://a.example.com/", Map.of(), 7L, null)).isNull();
    }

    private static String eq(String s) { return org.mockito.ArgumentMatchers.eq(s); }
}
