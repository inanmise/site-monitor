package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nöbet rutini "Kişiye bildir" GERÇEK PostgreSQL'de (2026-12-02) — H2'nin göremediği davranışlar: alıcı satırı / birleşik
 * yanıt postası / hatırlatma iddialarının (koşullu UPDATE) yarışında TEK kazanan, takılı SENDING'in UNKNOWN'a dönmesi ve bir
 * daha "bitirilememesi" (yeniden gönderilmez), ve gelen kutusu / kart / hatırlatma / takılı satır sorgularının büyük veride
 * dizin kullanması (tablo taraması yok).
 */
@PostgresIntegration
class OnCallRoutineSharePostgresTest {

    private final Long team = 910_000_000L + ThreadLocalRandom.current().nextInt(1_000_000);

    private static JdbcTemplate jdbc() {
        return PostgresIt.app().jdbc();
    }

    private static OnCallRoutineShareStore shares() {
        return PostgresIt.app().bean(OnCallRoutineShareStore.class);
    }

    @AfterEach
    void cleanup() {
        jdbc().update("DELETE FROM oncall_routine_share_recipients WHERE team_id = ?", team);
        jdbc().update("DELETE FROM oncall_routine_shares WHERE team_id = ?", team);
        jdbc().update("DELETE FROM oncall_routine_problem_comments WHERE team_id = ?", team);
    }

    private static <T> List<T> race(int n, Callable<T> body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CyclicBarrier barrier = new CyclicBarrier(n);
        try {
            List<Future<T>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return body.call();
                }));
            }
            List<T> out = new ArrayList<>();
            for (Future<T> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private Long recipient(String kind, String mailState, String mailDueAt) {
        String at = OnCallRoutineStore.ts(Instant.now());
        Long sid = shares().insertShare(team, kind, OnCallRoutineCodes.SRC_PROBLEM, 77L, null, "t1", "2026-11-26", "Başlık",
                "LOW", "Not", null, null, null, 10L, "Kişi A", at);
        return shares().insertRecipient(sid, team, kind, 77L, 11L, "Kişi B", false, mailState, null, mailDueAt, "PENDING", null, at);
    }

    @Test
    @DisplayName("alıcı satırı iddiası: 6 oturum aynı PENDING satırı ister → tam bir kazanan (iki pod aynı kişiye iki kez göndermez)")
    void recipientClaimRace() throws Exception {
        Long id = recipient(OnCallRoutineCodes.SHARE, "PENDING", null);
        String at = OnCallRoutineStore.ts(Instant.now());
        List<Integer> won = race(6, () -> shares().claim(id, at, "pod-" + Thread.currentThread().threadId()));
        assertThat(won.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
        assertThat(jdbc().queryForObject("SELECT state FROM oncall_routine_share_recipients WHERE id = ?", String.class, id))
                .isEqualTo("SENDING");
    }

    @Test
    @DisplayName("takılı SENDING → UNKNOWN yalnız kendi iddia damgasıyla; UNKNOWN satır bir daha bitirilemez / iddia edilemez")
    void staleSendingBecomesUnknownNeverResent() {
        Long id = recipient(OnCallRoutineCodes.SHARE, "PENDING", null);
        String claimedAt = "2026-11-26T06:00:00";
        assertThat(shares().claim(id, claimedAt, "pod-a")).isEqualTo(1);
        assertThat(shares().markUnknown(id, "2026-11-26T06:00:01", "2026-11-26T06:30:00")).as("başka iddia").isZero();
        assertThat(shares().markUnknown(id, claimedAt, "2026-11-26T06:30:00")).isEqualTo(1);
        assertThat(shares().markUnknown(id, claimedAt, "2026-11-26T06:31:00")).as("ikinci kez").isZero();
        assertThat(shares().finish(id, claimedAt, "SENT", null, "SENT", "2026-11-26T06:32:00", null, "SENT", null, "2026-11-26T06:32:00"))
                .as("geç biten eski gönderici durumu yazamaz").isZero();
        assertThat(shares().claim(id, "2026-11-26T06:40:00", "pod-b")).as("UNKNOWN yeniden iddia edilmez").isZero();
        assertThat(jdbc().queryForObject("SELECT state FROM oncall_routine_share_recipients WHERE id = ?", String.class, id))
                .isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("birleşik yanıt postası ve hatırlatma iddiaları: 6 oturum → tam bir kazanan")
    void digestAndReminderClaimRace() throws Exception {
        Long digest = recipient(OnCallRoutineCodes.SHARE_REPLY, "WAIT", "2026-11-26T06:10:00");
        jdbc().update("UPDATE oncall_routine_share_recipients SET state = 'DONE' WHERE id = ?", digest);
        String at = OnCallRoutineStore.ts(Instant.now());
        List<Integer> d = race(6, () -> shares().claimDigest(digest, at));
        assertThat(d.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);

        Long remind = recipient(OnCallRoutineCodes.SHARE, "PENDING", null);
        jdbc().update("UPDATE oncall_routine_share_recipients SET state = 'DONE', push_state = 'SENT' WHERE id = ?", remind);
        List<Integer> r = race(6, () -> shares().claimReminder(remind, at));
        assertThat(r.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
    }

    @Test
    @DisplayName("büyük veride gelen kutusu / kart / görülmemiş / hatırlatma / takılı satır / son bildirim sorguları dizin kullanır")
    void queriesUseIndexes() throws Exception {
        // 40 000 alıcı satırı (400 kişi × 100 sorun), 20 000 gönderim, 4 000 yanıt — 2 yıla yayılmış
        jdbc().update("INSERT INTO oncall_routine_shares (team_id, kind, source_kind, problem_id, item_id, task_id, routine_day, "
                + "title, severity, excerpt, message, sender_id, sender_name, created_at) "
                + "SELECT ?, CASE WHEN g % 10 = 0 THEN 'ASSIGN' ELSE 'SHARE' END, "
                + "CASE WHEN g % 3 = 0 THEN 'ITEM_NOTE' ELSE 'PROBLEM' END, 1000000 + (g % 2000), 2000000 + (g % 5000), 't1', "
                + "to_char(DATE '2025-01-01' + (g % 700), 'YYYY-MM-DD'), 'Başlık', 'LOW', 'Not', NULL, 10 + (g % 50), 'Kişi', "
                + "to_char(TIMESTAMP '2025-01-01 09:00:00' + (g || ' minutes')::interval * 50, 'YYYY-MM-DD\"T\"HH24:MI:SS') "
                + "FROM generate_series(1, 20000) g", team);
        jdbc().update("INSERT INTO oncall_routine_share_recipients (share_id, team_id, kind, problem_id, user_id, user_name, "
                + "external, state, mail_state, push_state, seen_at, reminded_at, remind_state, created_at) "
                + "SELECT s.id, s.team_id, s.kind, s.problem_id, 5000 + ((s.id + k) % 400), 'Kişi', FALSE, 'DONE', 'SENT', 'SENT', "
                + "CASE WHEN (s.id + k) % 4 = 0 THEN NULL ELSE s.created_at END, "
                + "CASE WHEN (s.id + k) % 5 = 0 THEN s.created_at ELSE NULL END, "
                + "CASE WHEN (s.id + k) % 5 = 0 THEN 'SENT' ELSE NULL END, s.created_at "
                + "FROM oncall_routine_shares s, generate_series(1, 2) k WHERE s.team_id = ?", team);
        jdbc().update("INSERT INTO oncall_routine_problem_comments (problem_id, team_id, body, author_id, author_name, created_at) "
                + "SELECT 1000000 + (g % 2000), ?, 'Yanıt', 10, 'Kişi', '2026-01-01T00:00:00' FROM generate_series(1, 4000) g", team);
        jdbc().execute("ANALYZE oncall_routine_shares");
        jdbc().execute("ANALYZE oncall_routine_share_recipients");
        jdbc().execute("ANALYZE oncall_routine_problem_comments");
        String r = "oncall_routine_share_recipients";
        try (Connection c = PostgresIt.app().newSession(); Statement st = c.createStatement()) {
            st.execute("SET enable_seqscan = off");
            // Gelen kutusu + görülmemiş sayısı (her rozet yoklamasında)
            assertIndexed(plan(st, "SELECT r.id FROM " + r + " r JOIN oncall_routine_shares s ON s.id = r.share_id "
                    + "WHERE r.user_id = 5007 AND r.kind IN ('SHARE', 'ASSIGN') AND r.created_at >= '2026-10-01T00:00:00' "
                    + "AND r.seen_at IS NULL ORDER BY r.id DESC LIMIT 200"), r, "idx_orsr_user_seen");
            assertIndexed(plan(st, "SELECT COUNT(*) FROM " + r + " WHERE user_id = 5007 AND kind IN ('SHARE', 'ASSIGN') "
                    + "AND seen_at IS NULL AND created_at >= '2026-10-01T00:00:00'"), r, "idx_orsr_user_seen");
            // Sorun kartı: bildirilenler + görülmemiş (gün sayfası her açılışta)
            assertIndexed(plan(st, "SELECT id FROM (SELECT x.*, ROW_NUMBER() OVER (PARTITION BY x.problem_id ORDER BY x.id DESC) AS rp "
                    + "FROM (SELECT id, problem_id, user_id, ROW_NUMBER() OVER (PARTITION BY problem_id, user_id ORDER BY id DESC) AS ru "
                    + "FROM " + r + " WHERE kind IN ('SHARE', 'ASSIGN') AND problem_id IN (1000001, 1000002, 1000003)) x "
                    + "WHERE x.ru = 1) y WHERE y.rp <= 20 ORDER BY id DESC"), r, "idx_orsr_problem");
            assertIndexed(plan(st, "SELECT problem_id, COUNT(*) FROM " + r + " WHERE user_id = 5007 AND seen_at IS NULL "
                    + "AND kind IN ('SHARE', 'ASSIGN') AND problem_id IN (1000001, 1000002) GROUP BY problem_id"), r, "idx_orsr_");
            // Yanıtlar
            assertIndexed(plan(st, "SELECT id FROM oncall_routine_problem_comments WHERE problem_id = 1000001 ORDER BY id DESC LIMIT 200"),
                    "oncall_routine_problem_comments", "idx_orpc_problem");
            // İş turu: hatırlatma adayları (son 24 sa), takılı satırlar, bekleyenler, birleşik posta, takılı hatırlatma
            assertIndexed(plan(st, "SELECT id FROM " + r + " WHERE kind IN ('SHARE', 'ASSIGN') AND state = 'DONE' AND push_state = 'SENT' "
                    + "AND seen_at IS NULL AND reminded_at IS NULL AND (remind_state IS NULL OR remind_state = 'MUTED') "
                    + "AND created_at >= '2026-11-25T00:00:00' AND created_at <= '2026-11-26T08:00:00' ORDER BY id LIMIT 200"),
                    r, "idx_orsr_created");
            assertIndexed(plan(st, "SELECT id FROM " + r + " WHERE state = 'SENDING' AND claimed_at < '2026-11-26T08:00:00' "
                    + "ORDER BY id LIMIT 200"), r, "idx_orsr_state_claimed");
            assertIndexed(plan(st, "SELECT id FROM " + r + " WHERE state = 'PENDING' AND id > 0 ORDER BY id LIMIT 200"),
                    r, "idx_orsr_state_claimed");
            assertIndexed(plan(st, "SELECT id FROM " + r + " WHERE mail_state = 'WAIT' AND state = 'DONE' "
                    + "AND mail_due_at <= '2026-11-26T08:00:00' ORDER BY id LIMIT 200"), r, "idx_orsr_mail_due");
            assertIndexed(plan(st, "SELECT id FROM " + r + " WHERE remind_state = 'SENDING' AND reminded_at < '2026-11-26T08:00:00' "
                    + "ORDER BY id LIMIT 200"), r, "idx_orsr_remind");
            // "10 dk içinde bildirildi mi" (sorun / görev notu / gün notu) ve gönderen başına saatlik sınır
            String recent = " AND s.created_at >= '2026-11-26T07:50:00' AND r.user_id IN (5001, 5002)";
            assertIndexed(plan(st, "SELECT DISTINCT r.user_id FROM " + r + " r JOIN oncall_routine_shares s ON s.id = r.share_id "
                    + "WHERE s.kind = 'SHARE' AND s.problem_id = 1000001" + recent), "oncall_routine_shares", "idx_ors_problem");
            assertIndexed(plan(st, "SELECT DISTINCT r.user_id FROM " + r + " r JOIN oncall_routine_shares s ON s.id = r.share_id "
                    + "WHERE s.kind = 'SHARE' AND s.item_id = 2000001 AND s.source_kind = 'ITEM_NOTE'" + recent),
                    "oncall_routine_shares", "idx_ors_item");
            assertIndexed(plan(st, "SELECT DISTINCT r.user_id FROM " + r + " r JOIN oncall_routine_shares s ON s.id = r.share_id "
                    + "WHERE s.kind = 'SHARE' AND s.team_id = " + team + " AND s.routine_day = '2026-11-26' AND s.source_kind = 'DAY_NOTE'"
                    + recent), "oncall_routine_shares", "idx_ors_team_created");
            assertIndexed(plan(st, "SELECT created_at FROM oncall_routine_shares WHERE sender_id = 12 AND kind = 'SHARE' "
                    + "AND created_at >= '2026-11-26T07:00:00' ORDER BY created_at LIMIT 31"), "oncall_routine_shares", "idx_ors_sender_created");
        }
        // Gerçek depo yöntemleri büyük veride doğru sonuç verir (sorgu biçimi = yukarıdaki planlar)
        // kişi 5008: (s.id + k) ≡ 8 (mod 400) → mod 4 = 0 → seen_at NULL satırları var (5007 hepsini görmüş)
        assertThat(shares().countUnseen(5008L, "2025-01-01T00:00:00")).isPositive();
        assertThat(shares().cardRecipients(List.of(1_000_001L, 1_000_002L), 20)).isNotEmpty();
        assertThat(shares().recentlyNotified(OnCallRoutineCodes.SRC_ITEM_NOTE, null, 2_000_001L, team, null,
                Set.of(5001L, 5002L), "2025-01-01T00:00:00")).isNotNull();
    }

    private Long recipientOf(String kind, long problemId, String mailState, String mailDueAt) {
        String at = OnCallRoutineStore.ts(Instant.now());
        Long sid = shares().insertShare(team, kind, OnCallRoutineCodes.SRC_PROBLEM, problemId, null, "t1", "2026-11-26", "Başlık",
                "LOW", "Not", null, null, null, 10L, "Kişi A", at);
        return shares().insertRecipient(sid, team, kind, problemId, 11L, "Kişi B", false, mailState, null, mailDueAt, "PENDING",
                null, at);
    }

    /** "Canlı" sınırı gelecekte: ana gönderimi süren her satır yarıda kalmış sayılır. */
    private static final String FAR_FUTURE = "9999-01-01T00:00:00";

    private String col(String column, Long id) {
        return jdbc().queryForObject("SELECT " + column + " FROM oncall_routine_share_recipients WHERE id = ?", String.class, id);
    }

    @Test
    @DisplayName("inceleme 2026-12-03: grup özet iddiası tek UPDATE, yarıda kalan WAIT → UNKNOWN, hatırlatma kapatma, e-posta tam adres — "
            + "gerçek PostgreSQL'de")
    void reviewFixStatementsOnPostgres() {
        long problem = 880_000_000L + ThreadLocalRandom.current().nextInt(1_000_000);
        // Grup: 3 özet bekleyen satır; biri başka bir iddiayla alınmış → toplu iddia kalanları alır, kim alındı damgayla okunur
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) ids.add(recipientOf(OnCallRoutineCodes.SHARE_REPLY, problem, "WAIT", "2026-11-26T06:10:00"));
        jdbc().update("UPDATE oncall_routine_share_recipients SET state = 'DONE' WHERE team_id = ?", team);
        assertThat(shares().dueDigestIds(problem, 11L, "2026-11-26T07:00:00", 200)).containsExactlyElementsOf(ids);
        assertThat(shares().waitingReplyDue(problem, 11L, FAR_FUTURE)).isEqualTo("2026-11-26T06:10:00");
        assertThat(shares().claimDigest(ids.get(0), "2026-11-26T07:00:00")).isEqualTo(1);
        assertThat(shares().claimDigestIds(ids, "2026-11-26T07:00:01")).isEqualTo(2);
        assertThat(shares().claimDigestIds(ids, "2026-11-26T07:00:02")).isZero();
        assertThat(shares().claimedDigestRows(ids, "2026-11-26T07:00:01")).extracting(OnCallRoutineShareStore.RecipientRow::id)
                .containsExactlyElementsOf(ids.subList(1, 3));
        assertThat(shares().waitingReplyDue(problem, 11L, FAR_FUTURE)).isNull();
        // Ana gönderimi yarıda kalan WAIT satırı: SENDING iken de, UNKNOWN olunca da yeni yanıtın zamanını belirlemez
        Long w = recipientOf(OnCallRoutineCodes.SHARE_REPLY, problem, "WAIT", "2026-11-26T06:20:00");
        assertThat(shares().claim(w, "2026-11-26T06:00:00", "olu-pod")).isEqualTo(1);
        assertThat(shares().waitingReplyDue(problem, 11L, FAR_FUTURE)).isNull();
        assertThat(shares().pendingReplySibling(problem, 11L, FAR_FUTURE)).isFalse();
        // inceleme 2026-12-24 #9: son 10 dk içinde yazılmış, ana gönderimi süren satır canlıdır — yeni yanıt onun grubuna katılır
        assertThat(shares().waitingReplyDue(problem, 11L, "2000-01-01T00:00:00")).isEqualTo("2026-11-26T06:20:00");
        assertThat(shares().pendingReplySibling(problem, 11L, "2000-01-01T00:00:00")).isTrue();
        assertThat(shares().markUnknown(w, "2026-11-26T06:00:00", "2026-11-26T06:30:00")).isEqualTo(1);
        assertThat(col("state", w)).isEqualTo("UNKNOWN");
        assertThat(col("mail_state", w)).isEqualTo("UNKNOWN");
        assertThat(shares().dueDigests("2026-11-26T09:00:00", 500)).extracting(OnCallRoutineShareStore.RecipientRow::id)
                .doesNotContain(w);
        // Hatırlatma kapatma: yalnız istenen türler, yalnız görülmemiş + hatırlatılmamış satırlar
        long p2 = problem + 1;
        Long share = recipientOf(OnCallRoutineCodes.SHARE, p2, "PENDING", null);
        Long assign = recipientOf(OnCallRoutineCodes.SHARE_ASSIGN, p2, "PENDING", null);
        Long seen = recipientOf(OnCallRoutineCodes.SHARE, p2, "PENDING", null);
        Long reminded = recipientOf(OnCallRoutineCodes.SHARE, p2, "PENDING", null);
        jdbc().update("UPDATE oncall_routine_share_recipients SET seen_at = '2026-11-26T06:00:00' WHERE id = ?", seen);
        jdbc().update("UPDATE oncall_routine_share_recipients SET reminded_at = '2026-11-26T06:00:00', remind_state = 'SENT' "
                + "WHERE id = ?", reminded);
        assertThat(shares().skipRemindersOfProblem(p2, List.of(OnCallRoutineCodes.SHARE_ASSIGN))).isEqualTo(1);
        assertThat(col("remind_state", assign)).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        assertThat(col("remind_state", share)).isNull();
        assertThat(shares().skipRemindersOfProblem(p2, List.of(OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SHARE_ASSIGN)))
                .isEqualTo(1);
        assertThat(col("remind_state", share)).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        assertThat(col("remind_state", seen)).isNull();
        assertThat(col("remind_state", reminded)).isEqualTo("SENT");
        assertThat(shares().skipReminder(share, OnCallRoutineShareStore.REMIND_NO_ACCESS)).as("kapanmış satır").isZero();
        // Kişi araması: e-posta parçası eşleşmez, tam adres (harf / boşluk duyarsız) eşleşir
        String tag = "zqpg" + ThreadLocalRandom.current().nextInt(1_000_000);
        try {
            jdbc().update("INSERT INTO app_users (username, display_name, email, active, system_role) VALUES (?, ?, ?, TRUE, 'USER')",
                    tag, "Zq Arama " + tag, " " + tag + ".kisi@ornek.example ");
            assertThat(shares().searchActiveUsers(tag + ".kisi", 20)).isEmpty();
            assertThat(shares().searchActiveUsers("ornek.example", 20)).extracting(OnCallRoutineShareStore.PersonHit::username)
                    .doesNotContain(tag);
            assertThat(shares().searchActiveUsers(tag + ".KISI@ORNEK.EXAMPLE", 20))
                    .extracting(OnCallRoutineShareStore.PersonHit::username).containsExactly(tag);
            assertThat(shares().searchActiveUsers(tag, 20)).extracting(OnCallRoutineShareStore.PersonHit::username)
                    .containsExactly(tag);
        } finally {
            jdbc().update("DELETE FROM app_users WHERE username = ?", tag);
        }
    }

    private static void assertIndexed(String plan, String table, String index) {
        assertThat(plan).as(plan).doesNotContain("Seq Scan on " + table).contains(index);
    }

    private static String plan(Statement st, String sql) throws Exception {
        StringBuilder b = new StringBuilder();
        try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
            while (rs.next()) b.append(rs.getString(1)).append('\n');
        }
        return b.toString();
    }
}
