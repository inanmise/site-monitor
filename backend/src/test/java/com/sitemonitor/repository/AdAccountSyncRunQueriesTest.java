package com.sitemonitor.repository;

import com.sitemonitor.model.AdAccountSyncRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AD eşitlemesi bildiriminin yarıda kalma sorguları (gerçek JPQL, H2): kapanmış ama bildirimi sahiplenilmemiş turlar ve
 * sahiplenilip sonucu yazılmamış (SENDING) bildirimler; UNKNOWN geçişi koşullu (iki pod tek iz).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdAccountSyncRunQueriesTest {

    @Autowired AdAccountSyncRunRepository runs;

    @BeforeEach
    void clean() { runs.deleteAll(); }

    private long run(String status, String finishedAt) {
        AdAccountSyncRun r = new AdAccountSyncRun();
        r.setStatus(status);
        r.setStartedAt("2026-12-03T00:00:00");
        r.setFinishedAt(finishedAt);
        return runs.save(r).getId();
    }

    @Test
    @DisplayName("bildirimi sahiplenilmemiş kapanmış turlar: yalnız DONE / INTERRUPTED, NULL durum, sınırdan önce kapanmış")
    void findUnnotified() {
        long done = run(AdAccountSyncRun.DONE, "2026-12-03T01:00:00");
        long interrupted = run(AdAccountSyncRun.INTERRUPTED, "2026-12-03T01:00:00");
        long fresh = run(AdAccountSyncRun.DONE, "2026-12-03T02:25:00");
        long aborted = run(AdAccountSyncRun.ABORTED, "2026-12-03T01:00:00");
        long none = run(AdAccountSyncRun.DONE, "2026-12-03T01:00:00");
        runs.markNotifyNone(none);
        long running = run(AdAccountSyncRun.RUNNING, null);

        assertThat(runs.findUnnotified("2026-12-03T02:20:00", PageRequest.of(0, 10)))
                .extracting(AdAccountSyncRun::getId).containsExactly(done, interrupted);
        assertThat(fresh + aborted + running).isPositive();
    }

    @Test
    @DisplayName("SENDING bildirim bayatlayınca UNKNOWN; koşullu — ikinci deneme 0 satır, sorgu artık döndürmez")
    void staleSendingToUnknown() {
        long id = run(AdAccountSyncRun.DONE, "2026-12-03T00:30:00");
        assertThat(runs.claimNotify(id)).isEqualTo(1);
        long young = run(AdAccountSyncRun.DONE, "2026-12-03T02:00:00");
        assertThat(runs.claimNotify(young)).isEqualTo(1);

        assertThat(runs.findStaleNotify("2026-12-03T01:30:00", PageRequest.of(0, 10)))
                .extracting(AdAccountSyncRun::getId).containsExactly(id);
        assertThat(runs.markNotifyUnknown(id)).isEqualTo(1);
        assertThat(runs.markNotifyUnknown(id)).isZero();
        assertThat(runs.findById(id).orElseThrow().getNotifyState()).isEqualTo("UNKNOWN");
        assertThat(runs.findStaleNotify("2026-12-03T01:30:00", PageRequest.of(0, 10))).isEmpty();
        // UNKNOWN satırı finishNotify ile ezilmez (geç kalan sahip)
        assertThat(runs.finishNotify(id, "SENT")).isZero();
    }
}
