package com.sitemonitor.service.report.executive;

import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.ExecutiveSummaryReportRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.retention.RetentionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sitemonitor.service.report.executive.ExecTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 12 aylık eğilim (2026-12-24 düzeltmeleri): koşunun paylaşılan belleği eğilime geçer (kurum geneli ay verisi koşu başına
 * bir kez okunur) ve alarm saklama süresiyle silinmiş ayların alarm değerleri "0" değil boş gösterilir.
 */
class ExecutiveTrendServiceTest {

    private static final YearMonth SEP = YearMonth.of(2026, 9);

    private final ExecutiveSummarySettings settings = mock(ExecutiveSummarySettings.class);
    private final CertificateService certs = mock(CertificateService.class);
    private final TeamRepository teams = mock(TeamRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ExecutiveSummaryReportRepository repo = mock(ExecutiveSummaryReportRepository.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ExecutiveSummaryService> provider = mock(ObjectProvider.class);
    private final ExecutiveTrendService trend = new ExecutiveTrendService(provider);

    @BeforeEach
    void setUp() {
        when(settings.availabilityTarget()).thenReturn(99.9);
        when(settings.renewalTargetDays()).thenReturn(30);
        when(repo.findByReportYearAndReportMonth(anyInt(), anyInt())).thenReturn(Optional.empty());
    }

    private ExecutiveSummaryService svc(List<ExecutiveSummarySection> sections) {
        ExecutiveSummaryService s = new ExecutiveSummaryService(sections, settings, certs, teams, jdbc, repo);
        s.setClock(() -> NOW);
        when(provider.getObject()).thenReturn(s);
        return s;
    }

    /** "noise" anahtarlı sayaçlı bölüm: ayın kurum geneli verisini paylaşılan bellekten ister (yükleme sayılır). */
    static final class CountingNoise implements ExecutiveSummarySection {
        final AtomicInteger loads = new AtomicInteger();
        @Override public String key() { return AlarmNoiseSection.KEY; }
        @Override public int order() { return 20; }
        @Override public String title() { return "Gürültü"; }
        @Override public SectionResult compute(ExecutiveSummaryContext ctx) {
            Integer n = ctx.shared("test.noise|" + ctx.month(), () -> { loads.incrementAndGet(); return 3; });
            return SectionResult.builder(key(), order(), title()).status(SectionResult.OK).headlineKpi("total_alarms")
                    .kpi(new SectionResult.Kpi("total_alarms", "Açılan alarm", n, "int", SectionResult.T_NEUTRAL,
                            null, List.of(), null, null, null))
                    .build();
        }
    }

    /** İlk çağrılarda veritabanı hatası (bölüm atar), sonra iyileşir. */
    static final class FlakyNoise implements ExecutiveSummarySection {
        volatile boolean fail = true;
        final AtomicInteger calls = new AtomicInteger();
        @Override public String key() { return AlarmNoiseSection.KEY; }
        @Override public int order() { return 20; }
        @Override public String title() { return "Gürültü"; }
        @Override public SectionResult compute(ExecutiveSummaryContext ctx) {
            calls.incrementAndGet();
            if (fail) throw new IllegalStateException("veritabanı geçici olarak yok");
            return SectionResult.builder(key(), order(), title()).status(SectionResult.OK).headlineKpi("total_alarms")
                    .kpi(new SectionResult.Kpi("total_alarms", "Açılan alarm", 4, "int", SectionResult.T_NEUTRAL,
                            null, List.of(), null, null, null))
                    .build();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> monthsOf(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("months");
    }

    /**
     * İnceleme 2026-12-25: bir ayın canlı hesabı hata verdiyse eğilim yarım saat bellekte kalmaz — ayları "veri yok"
     * gösteren kısmi sonuç kısa ömürlüdür, iyileşince gerçek değerler gelir; sağlıklı sonuç normal süre tutulur.
     */
    @Test
    @DisplayName("kısmi eğilim (bir ayın hesabı hata verdi) kısa tutulur; iyileşince değerler gelir, sağlıklı sonuç bellekte kalır")
    void partialTrendIsNotKeptForLong() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        trend.useClock(now::get);
        FlakyNoise noise = new FlakyNoise();
        svc(List.of(noise));

        Map<String, Object> first = trend.trend(null, SEP);
        assertThat(first).doesNotContainKey("partial_internal");
        assertThat(monthsOf(first)).hasSize(ExecutiveTrendService.MONTHS)
                .allSatisfy(m -> assertThat(m.get("alarms")).isNull());

        noise.fail = false;
        now.addAndGet(ExecutiveTrendService.PARTIAL_TTL_MS + 1);
        Map<String, Object> healed = trend.trend(null, SEP);
        assertThat(monthsOf(healed)).allSatisfy(m -> assertThat(m.get("alarms")).isEqualTo(4));

        int calls = noise.calls.get();
        now.addAndGet(ExecutiveTrendService.PARTIAL_TTL_MS + 1);
        trend.trend(null, SEP);
        assertThat(noise.calls.get()).as("sağlıklı sonuç normal ömrüyle bellekte").isEqualTo(calls);
    }

    @Test
    @DisplayName("kurum + 2 takım aynı koşuda: her ayın kurum geneli verisi koşu başına BİR kez okunur (eğilim koşu belleğini kullanır)")
    void runSharedMapReachesTrend() {
        CountingNoise noise = new CountingNoise();
        ExecutiveSummaryService s = svc(List.of(noise, new TrendSection(trend)));
        Map<String, Object> run = s.newRunShared();
        s.compute(SEP, null, run);
        s.compute(SEP, 5L, run);
        s.compute(SEP, 6L, run);
        // 12 ay (Ekim 2025 – Eylül 2026) — eskiden her kapsamın eğilimi kendi haritasıyla 12 ayı yeniden okurdu (1 + 3 × 12)
        assertThat(noise.loads.get()).isEqualTo(ExecutiveTrendService.MONTHS);
        assertThat(trend.rows(5L, SEP)).hasSize(ExecutiveTrendService.MONTHS)
                .allSatisfy(r -> assertThat(r.values().get("alarms")).isEqualTo(3));
    }

    @Test
    @DisplayName("alarm saklama süresi dolmuş ay: alarm / MTTA / MTTR boş (0 değil), satır işaretli, çeyrek toplamı yok, eğilimde not")
    void purgedMonthsAreNotZero() {
        AlertEventRepository alerts = mock(AlertEventRepository.class);
        when(alerts.findExecutiveRows(anyString(), anyString())).thenReturn(List.of());
        when(alerts.countCreatedBetween(anyString(), anyString())).thenReturn(0L);
        AlarmNoiseSection noise = new AlarmNoiseSection(alerts);
        noise.retentionService = mock(RetentionService.class);
        when(noise.retentionService.effectiveDays(any())).thenReturn(365);
        ExecutiveSummaryService s = svc(List.of(noise));

        Map<String, Object> out = trend.build(s, null, SEP);
        @SuppressWarnings("unchecked") List<Map<String, Object>> months = (List<Map<String, Object>>) out.get("months");
        // kesim = 2025-10-10T09:00Z: Ekim 2025 kesimden önce başlıyor → değer yok
        assertThat(months.get(0)).containsEntry("month", "2025-10").containsEntry("alarms_purged", true);
        assertThat(months.get(0).get("alarms")).isNull();
        assertThat(months.get(0).get("mtta")).isNull();
        assertThat(months.get(0).get("mttr")).isNull();
        // Kasım 2025 saklama içinde: gerçekten sıfır alarm
        assertThat(months.get(1)).containsEntry("month", "2025-11").containsEntry("alarms", 0)
                .doesNotContainKey("alarms_purged");
        @SuppressWarnings("unchecked") List<Map<String, Object>> quarters = (List<Map<String, Object>>) out.get("quarters");
        assertThat(quarters.get(0)).containsEntry("quarter", "2025-Q4");
        assertThat(quarters.get(0).get("alarms")).isNull();                 // Ekim bilinmiyor → çeyrek toplamı verilmez

        @SuppressWarnings("unchecked") List<ExecutiveTrendService.Row> rows =
                (List<ExecutiveTrendService.Row>) out.get("rows_internal");
        SectionResult r = TrendSection.evaluate(SEP, rows);
        assertThat(ExecTestSupport.noteCodes(r)).contains("ALARMS_RETENTION");
    }
}
