package com.sitemonitor.service.mydash;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.MonitoringOverviewService;
import com.sitemonitor.service.OpenAlertsSummaryService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.UserPreferencesService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.HttpSession;
import org.springframework.mock.web.MockHttpSession;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Sabah özeti içeriği (P-D, 2026-12-25): KİŞİNİN KENDİ izin ve kapsamı (ekran uçlarıyla aynı çağrı), izin yoksa blok
 * "erişim yok", okuma hatası "okunamadı" (asla 0 / yeşil değil), pano seçimi ve kayıtlı görünüm bağlantıları.
 */
class MydashSummaryBuilderTest {

    PermissionService permissions;
    OpenAlertsSummaryService openAlerts;
    MonitoringOverviewService overview;
    CertificateService certificates;
    UserPreferencesService preferences;
    MydashSummaryBuilder builder;

    @BeforeEach
    void setUp() {
        permissions = mock(PermissionService.class);
        openAlerts = mock(OpenAlertsSummaryService.class);
        overview = mock(MonitoringOverviewService.class);
        certificates = mock(CertificateService.class);
        preferences = mock(UserPreferencesService.class);
        builder = new MydashSummaryBuilder(permissions, openAlerts, overview, certificates, preferences);
        when(permissions.allows(any(HttpSession.class), anyString(), anyString())).thenReturn(true);
        when(preferences.get(anyLong())).thenReturn(new UserPreferencesService.Snapshot(Map.of(), null));
        when(openAlerts.cached(anyBoolean(), any(), anyBoolean())).thenReturn(alertsData());
        when(overview.build(anyString(), any(), anyBoolean(), anyInt())).thenReturn(overviewData());
        when(certificates.getStatsForTeams(any())).thenReturn(Map.of("total_certificates", 12, "expired", 1,
                "expiring_in_7_days", 2, "expiring_in_30_days", 4, "error_count", 1));
        when(certificates.getAllLatestForTeams(any())).thenReturn(List.of(cert("b.example.com", 25),
                cert("a.example.com", 3), cert("far.example.com", 90), cert("neg.example.com", -2)));
    }

    private static MockHttpSession user() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "ayse");
        s.setAttribute("userId", 10L);
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(5L));
        return s;
    }

    private static CertificateDto cert(String domain, Integer days) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setDaysRemaining(days);
        c.setTeamName("Ödeme");
        return c;
    }

    private static Map<String, Object> alertsData() {
        Map<String, Object> http = new LinkedHashMap<>();
        http.put("unacked", 2L);
        http.put("levels", Map.of("critical", 1L, "high", 1L, "warning", 1L, "other", 0L));
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(Map.of("domain", "warn.example.com", "alert_level", "WARNING", "created_at", "2026-12-25T01:00:00",
                "acknowledged", false));
        items.add(Map.of("domain", "crit.example.com", "alert_level", "CRITICAL", "created_at", "2026-12-24T01:00:00",
                "acknowledged", true));
        items.add(Map.of("domain", "high.example.com", "alert_level", "HIGH", "created_at", "2026-12-25T02:00:00",
                "acknowledged", false));
        http.put("items", items);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tabs", Map.of("http", http));
        out.put("total", 3L);
        return out;
    }

    private static Map<String, Object> overviewData() {
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("active", 40L);
        totals.put("down", 2L);
        totals.put("stale", 1L);
        totals.put("unknown", 0L);
        totals.put("success_rate_window", 98.75);
        List<Map<String, Object>> monitors = List.of(
                Map.of("type", "ping", "name", "zeta", "status", "stale", "active", true, "team_name", "Ödeme"),
                Map.of("type", "http", "name", "alfa", "status", "down", "active", true, "team_name", "Ödeme"),
                Map.of("type", "http", "name", "paused", "status", "down", "active", false),
                Map.of("type", "port", "name", "ok", "status", "up", "active", true));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totals", totals);
        out.put("monitors", monitors);
        out.put("types", List.of(Map.of("key", "http")));
        return out;
    }

    @Test
    @DisplayName("Kapsam: USER oturumu ekran uçlarıyla AYNI çağrıyı yapar — kendi takımları, tüm-kurum DEĞİL")
    @SuppressWarnings("unchecked")
    void ownScope() {
        MydashSummary s = builder.build(user(), 10L, "main", List.of(), null);
        verify(openAlerts).cached(eq(false), eq(List.of(5L)), eq(false));
        org.mockito.ArgumentCaptor<Predicate<Long>> canView = org.mockito.ArgumentCaptor.forClass(Predicate.class);
        verify(overview).build(eq("T:5"), canView.capture(), eq(false), eq(24));
        assertThat(canView.getValue().test(5L)).isTrue();
        assertThat(canView.getValue().test(6L)).isFalse();
        verify(certificates).getStatsForTeams(List.of(5L));
        verify(certificates).getAllLatestForTeams(List.of(5L));
        assertThat(s.alerts().isOk()).isTrue();
        assertThat(s.monitors().isOk()).isTrue();
        assertThat(s.certs().isOk()).isTrue();
    }

    @Test
    @DisplayName("Kapsam: global görüntüleyici (AUDIT) tüm kurumu okur — null kapsam, global anahtar")
    void globalViewer() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("username", "denetci");
        s.setAttribute("systemRole", "AUDIT");
        builder.build(s, 11L, "main", List.of(), null);
        verify(openAlerts).cached(eq(true), isNull(), eq(false));
        verify(overview).build(eq("ALL"), any(), eq(true), eq(24));
        verify(certificates).getStatsForTeams(isNull());
    }

    @Test
    @DisplayName("İzin yoksa blok 'erişim yok' ve ilgili servis HİÇ çağrılmaz; okuma hatası 'okunamadı' (0 değil)")
    void noAccessAndUnreadable() {
        when(permissions.allows(any(HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(false);
        when(overview.build(anyString(), any(), anyBoolean(), anyInt())).thenThrow(new RuntimeException("db"));
        when(certificates.getAllLatestForTeams(any())).thenReturn(null);
        MydashSummary s = builder.build(user(), 10L, "main", List.of(), null);
        assertThat(s.alerts().state()).isEqualTo(MydashSummary.State.NO_ACCESS);
        verify(openAlerts, never()).cached(anyBoolean(), any(), anyBoolean());
        assertThat(s.monitors().state()).isEqualTo(MydashSummary.State.UNREADABLE);
        assertThat(s.certs().state()).isEqualTo(MydashSummary.State.UNREADABLE);
        assertThat(s.monitors().data()).isNull();
    }

    @Test
    @DisplayName("Alarm bloğu: seviyeler toplanır, satırlar önce seviye sonra en yeni (en çok 5)")
    void alertsBlock() {
        MydashSummary.AlertsData a = MydashSummaryBuilder.alertsOf(alertsData());
        assertThat(a.total()).isEqualTo(3);
        assertThat(a.critical()).isEqualTo(1);
        assertThat(a.high()).isEqualTo(1);
        assertThat(a.warning()).isEqualTo(1);
        assertThat(a.unacked()).isEqualTo(2);
        assertThat(a.top()).extracting(MydashSummary.AlertRow::domain)
                .containsExactly("crit.example.com", "high.example.com", "warn.example.com");
        assertThat(a.top().get(0).page()).isEqualTo("http");
        assertThat(MydashSummaryBuilder.alertsOf(Map.of()).top()).isEmpty();
    }

    @Test
    @DisplayName("İzleme bloğu: yalnız etkin down / stale satırları (önce down), oran; okunamayan tür 'kısmi'")
    void monitorsBlock() {
        MydashSummary.MonitorsData m = MydashSummaryBuilder.monitorsOf(overviewData());
        assertThat(m.active()).isEqualTo(40);
        assertThat(m.down()).isEqualTo(2);
        assertThat(m.successRate()).isEqualTo(98.75);
        assertThat(m.problems()).extracting(MydashSummary.MonitorRow::name).containsExactly("alfa", "zeta");
        assertThat(m.partial()).isFalse();
        Map<String, Object> partial = new LinkedHashMap<>(overviewData());
        partial.put("types", List.of(Map.of("key", "http", "checks_unavailable", true)));
        assertThat(MydashSummaryBuilder.monitorsOf(partial).partial()).isTrue();
        Map<String, Object> noRate = new LinkedHashMap<>(overviewData());
        noRate.put("totals", Map.of("active", 1L));
        assertThat(MydashSummaryBuilder.monitorsOf(noRate).successRate()).isNull();
    }

    @Test
    @DisplayName("Sertifika bloğu: ≤ 30 gün kalanlar en yakından, süresi geçmiş dahil; sayılar istatistikten")
    void certsBlock() {
        MydashSummary s = builder.build(user(), 10L, "main", List.of(), null);
        MydashSummary.CertsData c = s.certs().data();
        assertThat(c.total()).isEqualTo(12);
        assertThat(c.expired()).isEqualTo(1);
        assertThat(c.expiring7()).isEqualTo(2);
        assertThat(c.soonest()).extracting(MydashSummary.CertRow::domain)
                .containsExactly("neg.example.com", "a.example.com", "b.example.com");
    }

    @Test
    @DisplayName("Pano: yalnız seçilen panonun kutuları — alarm kutusu yoksa alarm okunmaz; bilinmeyen pano ana panoya düşer")
    void boardSelection() {
        Map<String, Object> dash = new LinkedHashMap<>();
        dash.put("name", "Ana");
        dash.put("widgets", List.of(Map.of("id", "a", "type", "alerts_open", "size", "sm")));
        dash.put("dashboards", List.of(Map.of("id", "sabah", "name", "Sabah", "widgets",
                List.of(Map.of("id", "c", "type", "stat_certs_week", "size", "sm"),
                        Map.of("id", "n", "type", "note", "size", "sm")))));
        when(preferences.get(10L)).thenReturn(new UserPreferencesService.Snapshot(Map.of("dashboard", dash), null));

        MydashSummary s = builder.build(user(), 10L, "sabah", List.of(), null);
        assertThat(s.dashboardName()).isEqualTo("Sabah");
        assertThat(s.dashboardFallback()).isFalse();
        assertThat(s.alerts()).isNull();
        assertThat(s.monitors()).isNull();
        assertThat(s.certs()).isNotNull();
        assertThat(s.otherBoxes()).isEqualTo(1);
        verify(openAlerts, never()).cached(anyBoolean(), any(), anyBoolean());

        MydashSummary gone = builder.build(user(), 10L, "silinmis", List.of(), null);
        assertThat(gone.dashboardFallback()).isTrue();
        assertThat(gone.dashboardName()).isEqualTo("Ana");
        assertThat(gone.alerts()).isNotNull();

        assertThat(MydashSummaryBuilder.boards(Map.of("dashboard", dash)))
                .extracting(MydashSummaryBuilder.BoardOption::id).containsExactly("main", "sabah");
    }

    @Test
    @DisplayName("Pano: hiç düzen yoksa varsayılan kutular (alarm + izleme + sertifika); tercih okunamazsa da varsayılan")
    void defaultBoard() {
        MydashSummary s = builder.build(user(), 10L, "main", List.of(), null);
        assertThat(s.alerts()).isNotNull();
        assertThat(s.monitors()).isNotNull();
        assertThat(s.certs()).isNotNull();
        when(preferences.get(10L)).thenThrow(new RuntimeException("db"));
        assertThat(builder.build(user(), 10L, "main", List.of(), null).alerts()).isNotNull();
    }

    @Test
    @DisplayName("Kayıtlı görünüm: hâlâ var olan görünüm bağlantı olur; silinmiş / bilinmeyen 'eksik' sayılır")
    void savedViews() {
        Map<String, Object> saved = Map.of("http", List.of(Map.of("name", "Kritik", "params", Map.of("stat", "down"))));
        when(preferences.get(10L)).thenReturn(new UserPreferencesService.Snapshot(Map.of("savedViews", saved), null));
        MydashSummary s = builder.build(user(), 10L, "main", List.of(
                new MydashMailRules.ViewRef("http", "Kritik"), new MydashMailRules.ViewRef("http", "Silindi"),
                new MydashMailRules.ViewRef("ping", "Yok")), "https://sm.example.com");
        assertThat(s.views()).hasSize(1);
        assertThat(s.views().get(0).url()).isEqualTo("https://sm.example.com/?tab=http&stat=down");
        assertThat(s.viewsMissing()).isEqualTo(2);
    }
}
