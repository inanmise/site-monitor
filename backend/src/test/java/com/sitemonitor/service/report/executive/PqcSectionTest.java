package com.sitemonitor.service.report.executive;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.crypto.PqcReadiness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sitemonitor.service.report.executive.ExecTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum geçişi paket E — yönetici özeti bölümü: seviye dağılımı (bilinmeyen asla "sorun yok" değil), kalan gün, kritik
 * varken ≤ 90 gün kritik / öncesi dikkat, en sık CA'lar, kurum kapsamında ay başı görüntüsünden değişim, takım kapsamı.
 */
class PqcSectionTest {

    private static CertificateDto cert(String domain, String level, String... cas) {
        CertificateDto d = new CertificateDto();
        d.setDomain(domain);
        d.setPqcLevel(level);
        d.setChromeP256CaSubjects(cas.length == 0 ? null : List.of(cas));
        return d;
    }

    private static final List<CertificateDto> LATEST = List.of(
            cert("a.example.com", PqcReadiness.CRITICAL, "CN=ECC CA 1"),
            cert("b.example.com", PqcReadiness.CRITICAL, "CN=ECC CA 1", "CN=ECC Root"),
            cert("c.example.com", PqcReadiness.CRITICAL, "CN=ECC CA 2"),
            cert("d.example.com", PqcReadiness.RISK),
            cert("e.example.com", PqcReadiness.READY),
            cert("f.example.com", null),
            cert("g.example.com", PqcReadiness.NOT_APPLICABLE));

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> levels(SectionResult r) {
        return (Map<String, Integer>) r.data().get("levels");
    }

    @Test
    @DisplayName("kurum kapsamı: dağılım bütün seviyeleri içerir, seviyesiz satır bilinmiyor; >90 gün dikkat")
    void orgDistributionAttention() {
        SectionResult r = new PqcSection().evaluate(ctx(SEP, NOW, 99.9, 30, LATEST, Map.of(), TEAMS), LATEST, null);
        assertThat(levels(r)).containsExactlyEntriesOf(new java.util.LinkedHashMap<>(Map.of()) {{
            put("CRITICAL", 3); put("RISK", 1); put("PARTIAL", 0); put("READY", 1); put("UNKNOWN", 1); put("NOT_APPLICABLE", 1);
        }});
        assertThat(r.status()).isEqualTo(SectionResult.ATTENTION);       // 1 Ekim 2026 → 165 gün
        assertThat(r.data().get("days_left")).isEqualTo(165L);
        assertThat(r.verdicts()).extracting(SectionResult.Verdict::code).containsExactly("COUNTDOWN", "UNKNOWN");
        assertThat(r.tables()).extracting(SectionResult.Table::code).containsExactly("levels", "top_cas");
        SectionResult.Table cas = r.tables().get(1);
        assertThat(cas.rows()).extracting(m -> m.get("ca") + "=" + m.get("certificates"))
                .containsExactly("CN=ECC CA 1=2", "CN=ECC CA 2=1", "CN=ECC Root=1");
        assertThat(noteCodes(r)).containsExactly("METHOD", "NO_MONTH_START");
        assertThat(r.snapshot()).isTrue();
    }

    @Test
    @DisplayName("kritik varken kurala ≤ 90 gün → kritik; kritik yok → tamam; kural yürürlükte → RULE_ACTIVE")
    void statusByDaysLeft() {
        Instant feb = Instant.parse("2027-02-05T09:00:00Z");
        SectionResult jan = new PqcSection().evaluate(ctx(YearMonth.of(2027, 1), feb, 99.9, 30, LATEST, Map.of(), TEAMS), LATEST, null);
        assertThat(jan.status()).isEqualTo(SectionResult.CRITICAL);     // 1 Şubat → 42 gün
        assertThat(jan.data().get("days_left")).isEqualTo(42L);

        List<CertificateDto> clean = List.of(cert("e.example.com", PqcReadiness.READY));
        SectionResult ok = new PqcSection().evaluate(ctx(YearMonth.of(2027, 1), feb, 99.9, 30, clean, Map.of(), TEAMS), clean, null);
        assertThat(ok.status()).isEqualTo(SectionResult.OK);
        assertThat(ok.verdicts()).extracting(SectionResult.Verdict::code).contains("NO_CRITICAL");

        Instant apr = Instant.parse("2027-04-05T09:00:00Z");
        SectionResult mar = new PqcSection().evaluate(ctx(YearMonth.of(2027, 3), apr, 99.9, 30, LATEST, Map.of(), TEAMS), LATEST, null);
        assertThat(mar.verdicts()).extracting(SectionResult.Verdict::code).first().isEqualTo("RULE_ACTIVE");
        assertThat(mar.status()).isEqualTo(SectionResult.CRITICAL);
    }

    @Test
    @DisplayName("sertifika yok → NO_DATA; göstergeler bilinmiyor (0 değil)")
    void noData() {
        SectionResult r = new PqcSection().evaluate(ctx(), List.of(), null);
        assertThat(r.status()).isEqualTo(SectionResult.NO_DATA);
        assertThat(r.kpis()).filteredOn(k -> k.code().equals("critical")).singleElement()
                .satisfies(k -> assertThat(k.value()).isNull());
    }

    @Test
    @DisplayName("kurum kapsamı: ay başı görüntüsü (pqc_daily, team_key 0) varsa kritik değişimi verilir")
    void monthStartDelta() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:pqcsec-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
        jdbc.execute("CREATE TABLE pqc_daily (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, snap_day VARCHAR(10), "
                + "team_key BIGINT, critical_count INT)");
        jdbc.update("INSERT INTO pqc_daily (snap_day, team_key, critical_count) VALUES ('2026-09-02', 0, 5), ('2026-09-01', 7, 9), "
                + "('2026-09-03', 0, 4)");
        SectionResult r = new PqcSection(jdbc).compute(ctx(SEP, NOW, 99.9, 30, LATEST, Map.of(), TEAMS));
        assertThat(r.data().get("critical_delta")).isEqualTo(-2);
        assertThat(r.data().get("month_start_day")).isEqualTo("2026-09-02");
        assertThat(noteCodes(r)).doesNotContain("NO_MONTH_START");
        assertThat(r.kpis()).filteredOn(k -> k.code().equals("critical")).singleElement()
                .satisfies(k -> assertThat(k.hintParams()).containsExactly(5));
    }

    @Test
    @DisplayName("takım kapsamı: yalnız takımın (SY ya da UG) kayıtları; aylık değişim yok, TEAM_SCOPE notu")
    void teamScope() {
        Map<String, ExecutiveSummaryContext.InventoryRow> inv = Map.of(
                "a.example.com", inv("a.example.com", 1L, null, 1, null),
                "b.example.com", inv("b.example.com", 2L, 1L, 1, null),
                "c.example.com", inv("c.example.com", 3L, null, 1, null));
        SectionResult r = new PqcSection().compute(teamCtx(1, LATEST, inv));
        assertThat(levels(r).get("CRITICAL")).isEqualTo(2);
        assertThat(noteCodes(r)).contains("TEAM_SCOPE").doesNotContain("NO_MONTH_START");
        assertThat(r.data().get("critical_delta")).isNull();
    }
}
