package com.sitemonitor.service.report.executive;

import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.sitemonitor.service.report.executive.ExecTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Alan adı kayıt bitişleri — bitiş tarihi bilinmeyen kayıt SORUNSUZ sayılmaz (2026-12-24). */
class DomainExpirationsSectionTest {

    private final DomainExpirationsSection section = new DomainExpirationsSection(
            mock(DomainMonitorRepository.class), mock(DomainCheckRepository.class));

    private static DomainExpirationsSection.Dom dom(String domain, Integer days) {
        return new DomainExpirationsSection.Dom(domain, domain, 1L, days, null, null);
    }

    @Test
    @DisplayName("tarihi bilinenlerde yakında biten yok ama bilinmeyen var → DİKKAT + UNKNOWN (CLEAR30 değil)")
    void unknownExpiryIsNotClear() {
        SectionResult r = section.evaluate(ctx(), List.of(dom("a.com", 75), dom("b.com", null)));
        assertThat(r.status()).isEqualTo(SectionResult.ATTENTION);
        assertThat(verdictCodes(r)).containsExactly("UNKNOWN");
        assertThat(r.verdicts().get(0).tone()).isEqualTo(SectionResult.T_WARN);
        assertThat(r.verdicts().get(0).params()).containsExactly(1, 1);
        assertThat(r.verdicts().get(0).text()).contains("1 alan adının bitiş tarihi bilinmiyor");
        assertThat(kpi(r, "unknown").value()).isEqualTo(1);
    }

    @Test
    @DisplayName("hiçbir alan adının bitiş tarihi bilinmiyorsa VERİ YOK + ALL_UNKNOWN")
    void allUnknownIsNoData() {
        SectionResult r = section.evaluate(ctx(), List.of(dom("a.com", null), dom("b.com", null), dom("c.com", null)));
        assertThat(r.status()).isEqualTo(SectionResult.NO_DATA);
        assertThat(verdictCodes(r)).containsExactly("ALL_UNKNOWN");
        assertThat(r.verdicts().get(0).params()).containsExactly(3);
    }

    @Test
    @DisplayName("hepsinin tarihi biliniyor ve 30 gün içinde biten yok → SORUNSUZ + CLEAR30 (değişmedi)")
    void allKnownClear() {
        SectionResult r = section.evaluate(ctx(), List.of(dom("a.com", 75), dom("b.com", 200)));
        assertThat(r.status()).isEqualTo(SectionResult.OK);
        assertThat(verdictCodes(r)).containsExactly("CLEAR30");
    }

    @Test
    @DisplayName("süresi dolmuş + bilinmeyen → KRİTİK, UNKNOWN eklenmez (asıl bulgu öne çıkar)")
    void expiredWinsOverUnknown() {
        SectionResult r = section.evaluate(ctx(), List.of(dom("a.com", -2), dom("b.com", null)));
        assertThat(r.status()).isEqualTo(SectionResult.CRITICAL);
        assertThat(verdictCodes(r)).containsExactly("EXPIRED");
    }
}
