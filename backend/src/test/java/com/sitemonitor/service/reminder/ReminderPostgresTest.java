package com.sitemonitor.service.reminder;

import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.model.ReminderNotice;
import com.sitemonitor.repository.ReminderNoticeRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hatırlatmalar GERÇEK PostgreSQL'de (2026-12-11) — H2'nin göremediği davranışlar: bildirim talebinin benzersiz kısıtla
 * sahiplenilmesi (altı oturum aynı anda → tek kazanan, tek satır, kaybedenler bağlantıyı zehirlemez) ve bildirim turunun /
 * gelen kutusunun / talep okumalarının dizin kullanması (asla tablo taraması).
 */
@PostgresIntegration
class ReminderPostgresTest {

    private final long reminderId = 900_000_000L + ThreadLocalRandom.current().nextInt(1_000_000);

    private static JdbcTemplate jdbc() {
        return PostgresIt.app().jdbc();
    }

    private static ReminderNoticeRepository notices() {
        return PostgresIt.app().bean(ReminderNoticeRepository.class);
    }

    @AfterEach
    void cleanup() {
        jdbc().update("DELETE FROM reminder_notices WHERE reminder_id = ?", reminderId);
    }

    @Test
    @DisplayName("talep yarışı: 6 oturum aynı anı ister → tam bir kazanan, tek satır, kaybedenlerin bağlantısı sağlam")
    void claimRace() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CyclicBarrier barrier = new CyclicBarrier(6);
        try {
            List<Future<Boolean>> fs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                fs.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    ReminderNotice n = new ReminderNotice();
                    n.setReminderId(reminderId);
                    n.setKind("DUE");
                    n.setRefKey("due:2026-12-11");
                    n.setStatus("SENDING");
                    n.setAttempts(1);
                    n.setClaimedAt("2026-12-11T06:00:00Z");
                    n.setCreatedAt("2026-12-11T06:00:00Z");
                    try {
                        notices().saveAndFlush(n);
                        return true;
                    } catch (DataIntegrityViolationException dup) {
                        return false;
                    }
                }));
            }
            int won = 0;
            for (Future<Boolean> f : fs) if (f.get(30, TimeUnit.SECONDS)) won++;
            assertThat(won).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM reminder_notices WHERE reminder_id = ?", Integer.class,
                reminderId)).isEqualTo(1);
        // Kaybeden oturumlar havuza zehirli bağlantı bırakmadı: sonraki okuma çalışır.
        assertThat(notices().existsByStatus("SENDING")).isTrue();
    }

    @Test
    @DisplayName("dizin kullanımı: bildirim turu, gelen kutusu, talep okumaları, yarıda kalan / yeniden denenen talepler")
    void plansUseIndexes() throws Exception {
        jdbc().execute("ANALYZE reminders");
        jdbc().execute("ANALYZE reminder_notices");
        try (Connection c = PostgresIt.app().newSession(); Statement st = c.createStatement()) {
            st.execute("SET enable_seqscan = off");
            String round = plan(st, "SELECT id, due_date FROM reminders WHERE status = 'ACTIVE' AND id > 0 ORDER BY id LIMIT 500");
            assertThat(round).doesNotContain("Seq Scan on reminders");
            String inbox = plan(st, "SELECT id FROM reminders WHERE status = 'ACTIVE' AND due_date IS NOT NULL "
                    + "AND due_date <= '2026-12-18' ORDER BY due_date, id LIMIT 50");
            assertThat(inbox).doesNotContain("Seq Scan on reminders").contains("idx_rem_status_due");
            String claims = plan(st, "SELECT id FROM reminder_notices WHERE reminder_id IN (1, 2, 3) "
                    + "AND ref_key IN ('a', 'b')");
            assertThat(claims).doesNotContain("Seq Scan").contains("uq_remn_reminder_kind_ref");
            String stale = plan(st, "SELECT id FROM reminder_notices WHERE status = 'SENDING' "
                    + "AND claimed_at < '2026-12-11T00:00:00Z' ORDER BY id LIMIT 200");
            // Küçük tabloda planlayıcı ORDER BY id için birincil anahtarı seçebilir; ikisi de dizin.
            assertThat(stale).doesNotContain("Seq Scan");
            String staleRange = plan(st, "SELECT id FROM reminder_notices WHERE status = 'SENDING' "
                    + "AND claimed_at < '2026-12-11T00:00:00Z'");
            assertThat(staleRange).doesNotContain("Seq Scan").contains("idx_remn_status_claimed");
            String team = plan(st, "SELECT id FROM reminders WHERE owner_type = 'TEAM' AND team_id = 5");
            assertThat(team).doesNotContain("Seq Scan").contains("idx_rem_team");
            String personal = plan(st, "SELECT id FROM reminders WHERE owner_type = 'USER' AND owner_user_id = 5");
            assertThat(personal).doesNotContain("Seq Scan").contains("idx_rem_owner_user");
        }
    }

    private static String plan(Statement st, String sql) throws Exception {
        StringBuilder b = new StringBuilder();
        try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
            while (rs.next()) b.append(rs.getString(1)).append('\n');
        }
        return b.toString();
    }
}
