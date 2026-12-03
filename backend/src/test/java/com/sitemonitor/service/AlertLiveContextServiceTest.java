package com.sitemonitor.service;

import com.sitemonitor.model.DbQueryCheck;
import com.sitemonitor.model.DomainCheck;
import com.sitemonitor.model.HttpCheck;
import com.sitemonitor.model.ScriptedCheck;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.HttpCheckRepository;
import com.sitemonitor.repository.ScriptedCheckRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * Alarm penceresinin "Şu an" kartının veri kaynağı (İ1 madde 2, 2026-12-03): tür başına TEK "son kontrol" sorgusu; okuma
 * hatası {@link AlertLiveContextService.Unreadable} (çağıran "okunamadı" der, asla "kontrol yok"); kısa hata tek satır,
 * sorgu dizgisi maskeli, sınırlı; yalnız sağlıksız sonuçta yazılır; sertifika / nabız ailesinin tetik ucu yok.
 */
class AlertLiveContextServiceTest {

    AlertLiveContextService svc;
    HttpCheckRepository http;
    ScriptedCheckRepository scripted;
    DbQueryCheckRepository dbq;
    DomainCheckRepository domain;

    @BeforeEach
    void setUp() {
        svc = new AlertLiveContextService();
        svc.httpRepo = http = mock(HttpCheckRepository.class);
        svc.scriptedRepo = scripted = mock(ScriptedCheckRepository.class);
        svc.dbQueryRepo = dbq = mock(DbQueryCheckRepository.class);
        svc.domainRepo = domain = mock(DomainCheckRepository.class);
    }

    @Test
    @DisplayName("HTTP: başarısız son kontrol → down + maskeli kısa hata + bayraklar; sağlıklıda hata yazılmaz")
    void httpRow() {
        HttpCheck c = new HttpCheck();
        c.setCheckedAt("2026-12-03T08:15:00");
        c.setOk(false);
        c.setError("GET https://a.example.com/x?token=s3cr3t failed\nikinci satır");
        c.setManual(true);
        when(http.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.of(c));
        Map<String, Object> m = svc.lastCheck("http", 7L);
        assertThat(m).containsEntry("status", "down").containsEntry("last_check_at", "2026-12-03T08:15:00").containsEntry("manual", true);
        assertThat(String.valueOf(m.get("error_short"))).doesNotContain("s3cr3t").doesNotContain("ikinci");
        assertThat(m).doesNotContainKey("recheck");

        c.setOk(true);
        c.setManual(null);
        assertThat(svc.lastCheck("http", 7L)).containsEntry("status", "up").doesNotContainKeys("error_short", "manual");
        c.setOk(null);
        assertThat(svc.lastCheck("http", 7L)).containsEntry("status", "unknown");
    }

    @Test
    @DisplayName("kontrol yok → null; bilinmeyen / tetiksiz aile → null ve sorgu yok; depo yok → null")
    void noneAndUnknown() {
        when(http.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.empty());
        assertThat(svc.lastCheck("http", 7L)).isNull();
        assertThat(svc.lastCheck("cert", 7L)).isNull();
        assertThat(svc.lastCheck("heartbeat", 7L)).isNull();
        assertThat(svc.lastCheck(null, 7L)).isNull();
        assertThat(svc.lastCheck("http", null)).isNull();
        assertThat(svc.lastCheck("ping", 7L)).isNull();   // depo enjekte edilmedi
        assertThat(AlertLiveContextService.checkable("http")).isTrue();
        assertThat(AlertLiveContextService.checkable("cert")).isFalse();
        assertThat(AlertLiveContextService.checkable("heartbeat")).isFalse();
        assertThat(AlertLiveContextService.checkable(null)).isFalse();
    }

    @Test
    @DisplayName("okuma hatası → Unreadable (mesaj yalnız istisna sınıfı — SQL / değer yok)")
    void unreadable() {
        when(http.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenThrow(new IllegalStateException("SELECT * FROM http_checks WHERE secret"));
        assertThatThrownBy(() -> svc.lastCheck("http", 7L))
                .isInstanceOf(AlertLiveContextService.Unreadable.class)
                .hasMessage("IllegalStateException");
    }

    @Test
    @DisplayName("tür durum eşlemeleri: sentetik, sorgu (BREACH = uyarı, UNKNOWN gri), alan adı")
    void statusMappings() {
        ScriptedCheck s = new ScriptedCheck();
        s.setCheckedAt("t"); s.setStatus("TIMEOUT"); s.setFailureReason("SCRIPT_PROCESS_TIMEOUT");
        when(scripted.findTopByMonitorIdOrderByCheckedAtDesc(1L)).thenReturn(Optional.of(s));
        assertThat(svc.lastCheck("scripted", 1L)).containsEntry("status", "down").containsEntry("failure_reason", "SCRIPT_PROCESS_TIMEOUT");
        s.setStatus("SKIPPED");
        assertThat(svc.lastCheck("scripted", 1L)).containsEntry("status", "unknown");

        DbQueryCheck d = new DbQueryCheck();
        d.setCheckedAt("t"); d.setStatus("BREACH"); d.setOk(true);
        when(dbq.findTopByMonitorIdOrderByCheckedAtDesc(2L)).thenReturn(Optional.of(d));
        assertThat(svc.lastCheck("dbquery", 2L)).containsEntry("status", "warn");
        d.setStatus("UNKNOWN");
        assertThat(svc.lastCheck("dbquery", 2L)).containsEntry("status", "unknown");
        d.setStatus(null); d.setOk(true);
        assertThat(svc.lastCheck("dbquery", 2L)).containsEntry("status", "unknown");   // belirsiz ≠ sağlıklı

        DomainCheck dc = new DomainCheck();
        dc.setCheckedAt("t"); dc.setStatus("EXPIRED");
        when(domain.findTopByMonitorIdOrderByCheckedAtDesc(3L)).thenReturn(Optional.of(dc));
        assertThat(svc.lastCheck("domain", 3L)).containsEntry("status", "down");
        dc.setStatus("UNKNOWN");
        assertThat(svc.lastCheck("domain", 3L)).containsEntry("status", "unknown");

        assertThat(AlertLiveContextService.pageStatus("DEGRADED", true)).isEqualTo("warn");
        assertThat(AlertLiveContextService.pageStatus(null, null)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("kısa hata: ≤ 200, vekil çifti bölünmez, uzun girdi önce sınırlanır")
    void shortErrorBounded() {
        String s = AlertLiveContextService.shortError("x".repeat(198) + "😀😀");
        assertThat(s.length()).isLessThanOrEqualTo(AlertLiveContextService.ERROR_MAX);
        assertThat(s).endsWith("…");
        assertThat(Character.isHighSurrogate(s.charAt(s.length() - 2))).isFalse();
        assertThat(AlertLiveContextService.shortError("   ")).isNull();
        assertThat(AlertLiveContextService.shortError(null)).isNull();
        long t0 = System.nanoTime();
        assertThat(AlertLiveContextService.shortError("?a=".repeat(2_000_000)).length()).isLessThanOrEqualTo(AlertLiveContextService.ERROR_MAX);
        assertThat(System.nanoTime() - t0).isLessThan(2_000_000_000L);
    }
}
