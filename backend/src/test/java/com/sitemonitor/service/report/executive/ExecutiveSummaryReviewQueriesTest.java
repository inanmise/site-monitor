package com.sitemonitor.service.report.executive;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.ExecutiveReportRow;
import com.sitemonitor.model.ExecutiveSummaryNote;
import com.sitemonitor.model.ExecutiveSummaryReport;
import com.sitemonitor.model.ExecutiveSummaryTeamReport;
import com.sitemonitor.repository.ExecutiveSummaryNoteRepository;
import com.sitemonitor.repository.ExecutiveSummaryReportRepository;
import com.sitemonitor.repository.ExecutiveSummaryTeamReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Gönderim öncesi gözden geçirme + ay notu (R2, 2026-12-10) — gerçek JPQL (H2, {@code NOT_SUPPORTED}: her yazım COMMIT):
 * bekletme yalnız BU talebin SENDING satırına, onay talebi yalnız okunan bekleme başlangıcına (iki onay → biri kazanır),
 * not sürüm denetimi + gönderilmiş ayda kilit + budama.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ExecutiveSummaryReviewQueriesTest {

    @Autowired ExecutiveSummaryReportRepository repo;
    @Autowired ExecutiveSummaryTeamReportRepository teamRepo;
    @Autowired ExecutiveSummaryNoteRepository noteRepo;

    private static final String CLAIM = "2026-10-01T06:00:00";
    private static final String STARTED = "2026-10-01T06:00:05";

    @BeforeEach
    void clean() {
        repo.deleteAll();
        teamRepo.deleteAll();
        noteRepo.deleteAll();
    }

    private Long orgSending() {
        ExecutiveSummaryReport r = new ExecutiveSummaryReport();
        r.setReportYear(2026);
        r.setReportMonth(9);
        r.setStatus(ExecutiveSummaryReport.SENDING);
        r.setAttempts(1);
        r.setClaimedAt(CLAIM);
        return repo.saveAndFlush(r).getId();
    }

    @Test
    @DisplayName("kurum: bekletme yalnız bu talebe; onay talebi tek kazanan; varlık kaydı inceleme alanlarını silmez")
    void orgReviewClaims() {
        Long id = orgSending();
        assertThat(repo.finishAwaitingReview(id, "2026-10-01T05:00:00", "d", "s", "OK", "{}", STARTED)).as("başka talep").isZero();
        assertThat(repo.finishAwaitingReview(id, CLAIM, "d", "s", "OK", "{\"month\":\"2026-09\"}", STARTED)).isEqualTo(1);
        ExecutiveSummaryReport back = repo.findById(id).orElseThrow();
        assertThat(back.getStatus()).isEqualTo(ExecutiveReportRow.AWAITING_REVIEW);
        assertThat(back.getReviewState()).isEqualTo("PENDING");
        assertThat(back.getSentAt()).isEqualTo(STARTED);
        assertThat(back.getSummaryJson()).contains("2026-09");
        assertThat(repo.findByStatusIn(List.of(ExecutiveReportRow.AWAITING_REVIEW))).extracting(ExecutiveSummaryReport::getId)
                .containsExactly(id);

        back.setDetail("varlık kaydı");
        repo.saveAndFlush(back);
        assertThat(repo.findById(id).orElseThrow().getReviewState()).as("insertable/updatable=false").isEqualTo("PENDING");

        // İki onay (ya da onay + kendiliğinden gönderim): okunan bekleme başlangıcına koşullu — yalnız biri 1 satır
        assertThat(repo.claimReview(id, STARTED, "2026-10-02T08:00:00", "REVIEW_APPROVED", "ayse", "APPROVED")).isEqualTo(1);
        assertThat(repo.claimReview(id, STARTED, "2026-10-02T08:00:01", "REVIEW_AUTO", "system", "AUTO")).isZero();
        ExecutiveSummaryReport sending = repo.findById(id).orElseThrow();
        assertThat(sending.getStatus()).isEqualTo(ExecutiveSummaryReport.SENDING);
        assertThat(sending.getReviewState()).isEqualTo("APPROVED");
        assertThat(sending.getReviewedBy()).isEqualTo("ayse");
        assertThat(sending.getClaimedAt()).isEqualTo("2026-10-02T08:00:00");
    }

    @Test
    @DisplayName("takım: aynı sözleşme")
    void teamReviewClaims() {
        ExecutiveSummaryTeamReport r = new ExecutiveSummaryTeamReport();
        r.setTeamId(5L);
        r.setReportYear(2026);
        r.setReportMonth(9);
        r.setStatus(ExecutiveSummaryTeamReport.SENDING);
        r.setAttempts(1);
        r.setClaimedAt(CLAIM);
        Long id = teamRepo.saveAndFlush(r).getId();
        assertThat(teamRepo.finishAwaitingReview(id, CLAIM, "d", "s", "OK", "{}", STARTED)).isEqualTo(1);
        assertThat(teamRepo.findByStatusIn(List.of(ExecutiveReportRow.AWAITING_REVIEW))).hasSize(1);
        assertThat(teamRepo.claimReview(id, "2026-10-01T00:00:00", "x", "REVIEW_AUTO", "system", "AUTO")).as("eski başlangıç").isZero();
        assertThat(teamRepo.claimReview(id, STARTED, "2026-10-04T06:17:00", "REVIEW_AUTO", "system", "AUTO")).isEqualTo(1);
        assertThat(teamRepo.findById(id).orElseThrow().getReviewState()).isEqualTo("AUTO");
    }

    @Test
    @DisplayName("ay notu: sürüm denetimi, boş metin siler, gönderilmiş ayda kilit, budama")
    void notes() {
        ExecutiveSummaryNoteService svc = new ExecutiveSummaryNoteService(noteRepo, repo);
        svc.setTeamReportRepo(teamRepo);
        YearMonth m = YearMonth.of(2026, 9);

        assertThat(svc.view(null, m)).containsEntry("version", 0L).containsEntry("locked", false).containsEntry("text", "");
        assertThat(svc.save(null, m, "  **Önemli:** kesinti\r\n- madde  ", 0L, "Ayşe")).isTrue();
        assertThat(svc.noteFor(null, m).text()).isEqualTo("**Önemli:** kesinti\n- madde");
        long v = ((Number) svc.view(null, m).get("version")).longValue();
        assertThat(v).isPositive();
        assertThat(svc.save(null, m, "**Önemli:** kesinti\n- madde", v, "Ayşe")).as("aynı metin").isFalse();
        assertThatThrownBy(() -> svc.save(null, m, "başka", 0L, "Mehmet")).as("eski sürüm")
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThatThrownBy(() -> svc.save(null, m, "x".repeat(ExecutiveSummaryNoteService.MAX_CHARS + 1), v, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        // takım notu ayrı kapsam
        assertThat(svc.save(7L, m, "takım notu", 0L, "Can")).isTrue();
        assertThat(svc.noteFor(7L, m).text()).isEqualTo("takım notu");
        assertThat(svc.noteFor(null, m).text()).startsWith("**Önemli:**");

        // gönderilmiş ay: kilit
        Long id = orgSending();
        assertThat(svc.view(null, m)).containsEntry("locked", true);
        assertThatThrownBy(() -> svc.save(null, m, "geç not", v, "A"))
                .isInstanceOf(GlobalExceptionHandler.CodedConflictException.class);
        repo.deleteById(id);

        // boş metin siler
        assertThat(svc.save(null, m, "  ", v, "A")).isTrue();
        assertThat(svc.noteFor(null, m)).isNull();

        // budama: seçilebilir pencereden eskiler
        ExecutiveSummaryNote old = new ExecutiveSummaryNote();
        old.setScopeKey("org");
        old.setReportYear(2024);
        old.setReportMonth(1);
        old.setBody("eski");
        noteRepo.saveAndFlush(old);
        assertThat(svc.pruneOlderThan(YearMonth.of(2024, 10))).isEqualTo(1);
        assertThat(svc.noteFor(7L, m)).as("yeni not kalır").isNotNull();
    }
}
