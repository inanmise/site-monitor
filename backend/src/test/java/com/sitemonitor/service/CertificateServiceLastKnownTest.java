package com.sitemonitor.service;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateCheckRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S1 madde 1 (son bilinen bitiş) ve madde 10 (tier'a göre öneri kovaları) — {@link CertificateService}.
 * <ul>
 *   <li>başarılı okuma {@code last_ok_*} kolonlarını yazar, hatalı kontrol KORUR, elle yüklenen sertifika yazmaz;</li>
 *   <li>DTO son bilinen alanları yalnız hatalı satırda, okuma anındaki günle taşır;</li>
 *   <li>öneri kovaları tier satırı yoksa birebir 7 / 30 / 60, tier satırı varsa o tier'ın eşikleri; {@code renew_by}.</li>
 * </ul>
 */
class CertificateServiceLastKnownTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private LatestCheckRepository latestRepo;
    private CertificateInventoryRepository inventoryRepo;
    private AlertThresholdRepository thresholds;
    private CertificateCheckRepository checkRepo;
    private CertificateService service;

    @BeforeEach
    void setUp() {
        latestRepo = mock(LatestCheckRepository.class);
        inventoryRepo = mock(CertificateInventoryRepository.class);
        thresholds = mock(AlertThresholdRepository.class);
        when(thresholds.findFirstByActiveTrue()).thenReturn(Optional.empty());
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        when(checker.serializeSan(any())).thenReturn("[]");
        checkRepo = mock(CertificateCheckRepository.class);
        service = new CertificateService(checkRepo, latestRepo, checker, mock(MaintenanceService.class),
                inventoryRepo, new ObjectMapper(), mock(TeamRepository.class), thresholds, mock(ActivityLogService.class));
        ReflectionTestUtils.setField(service, "self", service);
    }

    private static Map<String, Object> ok(String domain, String notAfter, String fp) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", domain);
        m.put("status", "valid");
        m.put("warning", false);
        m.put("days_remaining", 40);
        m.put("not_after", notAfter);
        m.put("fingerprint", fp);
        m.put("checked_at", "2026-12-01T10:00:00");
        return m;
    }

    private static Map<String, Object> err(String domain) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", domain);
        m.put("status", "error");
        m.put("error", "Connection timed out");
        m.put("error_class", "NETWORK");
        m.put("checked_at", "2026-12-03T10:00:00");
        return m;
    }

    private LatestCheck lastSaved() {
        ArgumentCaptor<LatestCheck> cap = ArgumentCaptor.forClass(LatestCheck.class);
        verify(latestRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
        return cap.getAllValues().get(cap.getAllValues().size() - 1);
    }

    @Test
    @DisplayName("başarılı okuma last_ok_* yazar; ardından gelen HATALI kontrol bunları korur (not_after null olsa da)")
    void saveResult_okWritesErrorKeeps() {
        LatestCheck row = new LatestCheck();
        when(latestRepo.findById("a.example.com")).thenAnswer(inv -> Optional.of(row));
        when(latestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.saveResult(ok("a.example.com", "2027-01-12T23:59:59", "FP1"));
        LatestCheck afterOk = lastSaved();
        assertThat(afterOk.getLastOkNotAfter()).isEqualTo("2027-01-12T23:59:59");
        assertThat(afterOk.getLastOkFingerprint()).isEqualTo("FP1");
        assertThat(afterOk.getLastOkCheckedAt()).isEqualTo("2026-12-01T10:00:00");

        service.saveResult(err("a.example.com"));
        LatestCheck afterErr = lastSaved();
        assertThat(afterErr.getStatus()).isEqualTo("error");
        assertThat(afterErr.getNotAfter()).isNull();
        assertThat(afterErr.getLastOkNotAfter()).isEqualTo("2027-01-12T23:59:59");
        assertThat(afterErr.getLastOkFingerprint()).isEqualTo("FP1");
        assertThat(afterErr.getLastOkCheckedAt()).isEqualTo("2026-12-01T10:00:00");
    }

    @Test
    @DisplayName("elle yüklenen sertifika sonucu last_ok_* YAZMAZ (ağ ucu değil)")
    void saveResult_manualDoesNotWrite() {
        when(latestRepo.findById(any())).thenReturn(Optional.empty());
        Map<String, Object> m = ok("takip-anahtari", "2027-01-12T23:59:59", "FP1");
        m.put("manual", true);
        m.put("via", "upload");
        service.saveResult(m);
        assertThat(lastSaved().getLastOkNotAfter()).isNull();
    }

    @Test
    @DisplayName("DTO: son bilinen alanlar YALNIZ hatalı satırda; gün okuma anında; başarılı satırda yazılmaz")
    void dto_lastKnownOnlyOnErrorRow() {
        String in10 = ISO.format(Instant.now().plus(Duration.ofDays(10)).plusSeconds(3600));
        LatestCheck down = new LatestCheck();
        down.setDomain("down.example.com");
        down.setStatus("error");
        down.setLastOkNotAfter(in10);
        down.setLastOkCheckedAt("2026-11-28T10:00:00");
        CertificateDto d = CertificateDto.from(down, List.of(), List.of(), List.of());
        assertThat(d.getLastKnownDays()).isEqualTo(10);
        assertThat(d.getLastKnownNotAfter()).isEqualTo(in10);
        assertThat(d.getLastKnownSeenAt()).isEqualTo("2026-11-28T10:00:00");

        LatestCheck fine = new LatestCheck();
        fine.setDomain("fine.example.com");
        fine.setStatus("valid");
        fine.setLastOkNotAfter(in10);
        CertificateDto f = CertificateDto.from(fine, List.of(), List.of(), List.of());
        assertThat(f.getLastKnownDays()).isNull();
        assertThat(f.getLastKnownNotAfter()).isNull();

        LatestCheck neverSeen = new LatestCheck();
        neverSeen.setDomain("never.example.com");
        neverSeen.setStatus("error");
        assertThat(CertificateDto.from(neverSeen, List.of(), List.of(), List.of()).getLastKnownDays()).isNull();
    }

    private static com.sitemonitor.model.CertificateCheck check(String domain, String status, String checkedAt) {
        com.sitemonitor.model.CertificateCheck c = new com.sitemonitor.model.CertificateCheck();
        c.setDomain(domain);
        c.setStatus(status);
        c.setCheckedAt(checkedAt);
        return c;
    }

    @Test
    @DisplayName("M1: /history yanıtı (sertifika penceresinin SSL sekmesi) en yeni hatalı satırda last_known_* taşır — gerçek JSON biçimi")
    void history_errorRowCarriesLastKnown() throws Exception {
        String in10 = ISO.format(Instant.now().plus(Duration.ofDays(10)).plusSeconds(3600));
        when(checkRepo.findTopByDomainOrderByCheckedAtDesc("down.example.com", 30)).thenReturn(List.of(
                check("down.example.com", "error", "2026-12-03T08:00:00"),
                check("down.example.com", "valid", "2026-12-02T08:00:00")));
        LatestCheck lc = new LatestCheck();
        lc.setDomain("down.example.com");
        lc.setStatus("error");
        lc.setLastOkNotAfter(in10);
        lc.setLastOkCheckedAt("2026-12-02T08:00:00");
        when(latestRepo.findById("down.example.com")).thenReturn(Optional.of(lc));

        List<CertificateDto> rows = service.getHistory("down.example.com", 30);
        String json = new ObjectMapper().writeValueAsString(rows);
        var tree = new ObjectMapper().readTree(json);
        assertThat(tree.get(0).get("last_known_not_after").asText()).isEqualTo(in10);
        assertThat(tree.get(0).get("last_known_days").asInt()).isEqualTo(10);
        assertThat(tree.get(0).get("last_known_seen_at").asText()).isEqualTo("2026-12-02T08:00:00");
        assertThat(tree.get(1).has("last_known_not_after")).isFalse();
        verify(latestRepo, org.mockito.Mockito.times(1)).findById("down.example.com");
    }

    @Test
    @DisplayName("M1: en yeni satır başarılı ya da elle yüklenen (via=upload) ise last_known yok; latest_checks en çok bir kez okunur")
    void history_okOrUploadNoLastKnown() {
        when(checkRepo.findTopByDomainOrderByCheckedAtDesc("fine.example.com", 30)).thenReturn(List.of(
                check("fine.example.com", "valid", "2026-12-03T08:00:00")));
        assertThat(service.getHistory("fine.example.com", 30).get(0).getLastKnownNotAfter()).isNull();
        verify(latestRepo, org.mockito.Mockito.atMostOnce()).findById("fine.example.com");

        when(checkRepo.findTopByDomainOrderByCheckedAtDesc("up", 30)).thenReturn(List.of(check("up", "error", "2026-12-03T08:00:00")));
        LatestCheck lc = new LatestCheck();
        lc.setDomain("up");
        lc.setStatus("error");
        lc.setVia("upload");
        lc.setLastOkNotAfter(ISO.format(Instant.now().plus(Duration.ofDays(10))));
        when(latestRepo.findById("up")).thenReturn(Optional.of(lc));
        assertThat(service.getHistory("up", 30).get(0).getLastKnownNotAfter()).isNull();

        when(latestRepo.findById("boom")).thenThrow(new IllegalStateException("db"));
        when(checkRepo.findTopByDomainOrderByCheckedAtDesc("boom", 30)).thenReturn(List.of(check("boom", "error", "2026-12-03T08:00:00")));
        assertThat(service.getHistory("boom", 30)).hasSize(1);   // okuma hatası yanıtı bozmaz
    }

    @Test
    @DisplayName("L10: Uyarılar listesi elle yüklenen sertifikanın hatalı satırında son bilinen bitiş göstermez (ağ satırı gösterir)")
    void warnings_manualRowNoLastKnown() {
        com.sitemonitor.model.CertificateInventory net = new com.sitemonitor.model.CertificateInventory();
        net.setDomain("net.example.com");
        net.setActive(true);
        com.sitemonitor.model.CertificateInventory up = new com.sitemonitor.model.CertificateInventory();
        up.setDomain("upload-key");
        up.setActive(true);
        up.setCertSource(com.sitemonitor.model.CertificateInventory.SOURCE_MANUAL);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(net, up));
        String in10 = ISO.format(Instant.now().plus(Duration.ofDays(10)));
        List<LatestCheck> rows = new ArrayList<>();
        for (String d : List.of("net.example.com", "upload-key")) {
            LatestCheck lc = new LatestCheck();
            lc.setDomain(d);
            lc.setStatus("error");
            lc.setLastOkNotAfter(in10);
            rows.add(lc);
        }
        when(latestRepo.findByWarningTrueOrStatus("error")).thenReturn(rows);
        List<CertificateDto> out = service.getWarnings();
        assertThat(out).filteredOn(d -> "net.example.com".equals(d.getDomain())).singleElement()
                .satisfies(d -> assertThat(d.getLastKnownNotAfter()).isEqualTo(in10));
        assertThat(out).filteredOn(d -> "upload-key".equals(d.getDomain())).singleElement()
                .satisfies(d -> assertThat(d.getLastKnownNotAfter()).isNull());
    }

    // ── Madde 10: öneri kovaları ──────────────────────────────────────────────────────────────────────────────────

    private static CertificateDto cert(String domain, Integer tier, int days) {
        CertificateDto d = new CertificateDto();
        d.setDomain(domain);
        d.setStatus(days <= 30 ? "warning" : "valid");
        d.setDaysRemaining(days);
        d.setTier(tier);
        d.setNotAfter(ISO.format(Instant.parse("2026-12-03T09:00:00Z").plus(Duration.ofDays(days))));
        return d;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> advice(List<CertificateDto> rows) {
        return (List<Map<String, Object>>) ReflectionTestUtils.invokeMethod(service, "computeRenewalAdvice", new ArrayList<>(rows));
    }

    private static Map<String, Object> byDomain(List<Map<String, Object>> rows, String domain) {
        return rows.stream().filter(r -> domain.equals(r.get("domain"))).findFirst().orElse(null);
    }

    @Test
    @DisplayName("tier satırı YOK: kovalar birebir 7 / 30 / 60 (varsayılan eşik satırı değişmiş olsa da)")
    void advice_noTierRows_legacyBuckets() {
        AlertThreshold def = new AlertThreshold();
        def.setActive(true);
        def.setCriticalDays(14);
        def.setHighDays(21);
        def.setWarningDays(45);
        when(thresholds.findFirstByActiveTrue()).thenReturn(Optional.of(def));
        List<Map<String, Object>> rows = advice(List.of(cert("c7", 1, 7), cert("w8", 1, 8), cert("w30", 2, 30),
                cert("i31", null, 31), cert("i60", 3, 60), cert("none61", 1, 61)));
        assertThat(byDomain(rows, "c7")).containsEntry("code", "EXPIRING_CRITICAL").containsEntry("priority", "critical");
        assertThat(byDomain(rows, "w8")).containsEntry("code", "EXPIRING_WARNING");
        assertThat(byDomain(rows, "w30")).containsEntry("code", "EXPIRING_WARNING");
        assertThat(byDomain(rows, "i31")).containsEntry("code", "EXPIRING_INFO");
        assertThat(byDomain(rows, "i60")).containsEntry("code", "EXPIRING_INFO").containsEntry("window_days", 60);
        assertThat(byDomain(rows, "none61")).isNull();
    }

    @Test
    @DisplayName("tier satırı VAR: o tier'ın kritik / uyarı eşiği ve hazırlık penceresi; diğer tier'lar 7 / 30 / 60")
    void advice_tierRow_followsTierThresholds() {
        AlertThreshold t1 = new AlertThreshold();
        t1.setActive(true);
        t1.setTier(1);
        t1.setCriticalDays(14);
        t1.setHighDays(21);
        t1.setWarningDays(45);
        when(thresholds.findByActiveTrueAndTierIsNotNullOrderByIdAsc()).thenReturn(List.of(t1));
        List<Map<String, Object>> rows = advice(List.of(cert("t1-12", 1, 12), cert("t1-40", 1, 40), cert("t1-59", 1, 59),
                cert("t2-12", 2, 12), cert("t2-61", 2, 61)));
        assertThat(byDomain(rows, "t1-12")).containsEntry("code", "EXPIRING_CRITICAL").containsEntry("alert_level", "CRITICAL");
        assertThat(byDomain(rows, "t1-40")).containsEntry("code", "EXPIRING_WARNING");
        // bilgi penceresi = max(60, 45 + 14) = 60 → 59 bilgi
        assertThat(byDomain(rows, "t1-59")).containsEntry("code", "EXPIRING_INFO").containsEntry("window_days", 60);
        assertThat(byDomain(rows, "t2-12")).containsEntry("code", "EXPIRING_WARNING");
        assertThat(byDomain(rows, "t2-61")).isNull();
    }

    @Test
    @DisplayName("renew_by = bitiş − hazırlık (İstanbul günü); lead_days satırda; ulaşılamayan uç son görülen bitişi taşır")
    void advice_renewByAndUnreachable() {
        CertificateDto c = cert("lead", null, 20);
        c.setNotAfter("2026-12-23T22:30:00");   // İstanbul 24.12 01:30 → 14 gün öncesi 10.12
        CertificateDto down = new CertificateDto();
        down.setDomain("down");
        down.setStatus("error");
        down.setLastKnownDays(5);
        down.setLastKnownNotAfter("2026-12-08T10:00:00");
        down.setLastKnownSeenAt("2026-11-28T10:00:00");
        List<Map<String, Object>> rows = advice(List.of(c, down));
        assertThat(byDomain(rows, "lead")).containsEntry("lead_days", 14).containsEntry("renew_by", "2026-12-10");
        Map<String, Object> u = byDomain(rows, "down");
        assertThat(u).containsEntry("code", "UNREACHABLE").containsEntry("last_known_days", 5)
                .containsEntry("last_known_seen_at", "2026-11-28T10:00:00").doesNotContainKey("renew_by");
        assertThat((String) u.get("message")).contains("Son görülen sertifika 5 gün sonra bitiyor");
    }
}
