package com.sitemonitor.repository;

import com.sitemonitor.model.HeartbeatEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nabız zaman çizelgesinin ham satır sorgusu GERÇEK şemada (H2), inceleme 2026-12-25: tavan ({@code limit}) dolduğunda
 * EN YENİ satırlar okunur. Önceki artan sıra + LIMIT, 60 sn aralıklı bir izlemenin 7 günlük çizelgesinde (≈ 10 000 satır,
 * tavan 5000) yalnız ilk ~3,5 günü okuyordu — son günlerin kaçırılan / başarısız dönemleri çizelgede hiç görünmüyordu.
 * {@code NOT_SUPPORTED}: sorgu üretimdeki gibi bir işlem dışında koşar.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class HeartbeatTimelineQueryTest {

    @Autowired HeartbeatEventRepository repo;

    private HeartbeatEvent event(long monitorId, String signal, String at) {
        HeartbeatEvent e = new HeartbeatEvent();
        e.setMonitorId(monitorId);
        e.setSignal(signal);
        e.setOk(true);
        e.setLate(false);
        e.setReceivedAt(at);
        e.setReceivedMs(java.time.Instant.parse(at + "Z").toEpochMilli());
        return repo.save(e);
    }

    private static String at(Object[] row) {
        return java.time.Instant.ofEpochMilli(((Number) row[0]).longValue()).toString();
    }

    @Test
    @DisplayName("çizelge sorgusu: tavan dolunca EN YENİ satırlar kalır (yeniden eskiye), aralık dışı ve başka izleme dışarıda")
    void limitKeepsNewestRows() {
        try {
            event(31L, "SUCCESS", "2026-12-18T09:00:00");   // en eski — tavan dolunca düşer
            event(31L, "MISSED", "2026-12-19T09:00:00");
            event(31L, "SUCCESS", "2026-12-23T09:00:00");
            event(31L, "FAIL", "2026-12-24T09:00:00");
            event(31L, "SUCCESS", "2026-12-25T09:00:00");   // en yeni
            event(31L, "SUCCESS", "2026-12-26T09:00:00");   // aralık dışı (to sonrası)
            event(32L, "SUCCESS", "2026-12-25T10:00:00");   // başka izleme

            List<Object[]> rows = repo.timelineRaw(31L, "2026-12-18T00:00:00", "2026-12-25T23:59:59", 3);
            assertThat(rows).hasSize(3);
            assertThat(rows).extracting(HeartbeatTimelineQueryTest::at).containsExactly(
                    "2026-12-25T09:00:00Z", "2026-12-24T09:00:00Z", "2026-12-23T09:00:00Z");
            assertThat(rows).extracting(r -> r[1]).containsExactly("SUCCESS", "FAIL", "SUCCESS");

            List<Object[]> all = repo.timelineRaw(31L, "2026-12-18T00:00:00", "2026-12-25T23:59:59", 100);
            assertThat(all).hasSize(5);
            assertThat(at(all.get(4))).as("tavan dolmadıysa en eski satır da okunur").isEqualTo("2026-12-18T09:00:00Z");
        } finally {
            repo.deleteByMonitorId(31L);
            repo.deleteByMonitorId(32L);
        }
    }

    @Test
    @DisplayName("çizelge sorgusu: aynı saniyedeki satırlarda büyük kimlik önce gelir (kararlı sıra)")
    void sameSecondTieBreaksById() {
        try {
            HeartbeatEvent start = event(33L, "START", "2026-12-24T09:00:00");
            HeartbeatEvent done = event(33L, "SUCCESS", "2026-12-24T09:00:00");
            assertThat(done.getId()).isGreaterThan(start.getId());
            List<Object[]> rows = repo.timelineRaw(33L, "2026-12-24T00:00:00", "2026-12-24T23:59:59", 1);
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0)[1]).isEqualTo("SUCCESS");
        } finally {
            repo.deleteByMonitorId(33L);
        }
    }
}
