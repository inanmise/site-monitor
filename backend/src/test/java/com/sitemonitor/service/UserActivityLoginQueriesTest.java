package com.sitemonitor.service;

import com.sitemonitor.model.AuditLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.AuditLogRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Sistem Sağlığı → Kullanıcı/Oturum (2026-12-24 perf): login serisi satır yerine gruplanmış sayılardan, kişi zaman
 * çizelgesi yalnız o kişinin sınırlı satırlarından okunur. Gerçek JPQL H2 üstünde; sonuçlar satır satır hesaplanan
 * kahinle (eski yöntem) birebir karşılaştırılır.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class UserActivityLoginQueriesTest {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static final List<String> TYPES = List.of("LOGIN", "LOGIN_FAILED");

    @Autowired AuditLogRepository repo;

    private static AuditLog ev(String actor, String ip, String outcome, Instant when) {
        AuditLog a = new AuditLog();
        a.setEventType("SUCCESS".equals(outcome) ? "LOGIN" : "LOGIN_FAILED");
        a.setEventTime(ISO.format(when));
        a.setActor(actor);
        a.setIpAddress(ip);
        a.setOutcome(outcome);
        return a;
    }

    private UserActivityService service() {
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getInt(eq("site.monitor.ui.inactivity-minutes"), anyInt())).thenReturn(30);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsername(anyString())).thenReturn(java.util.Optional.empty());
        return new UserActivityService(repo, users, mock(TeamRepository.class), mock(UserService.class),
                mock(PageUsageService.class), mock(JdbcTemplate.class), settings);
    }

    @Test
    @DisplayName("dar login ve oturum satırları: gerçek JPQL, varlık sorgusuyla aynı alanlar ve sıra")
    void narrowLoginAndSessionRows() {
        Instant base = Instant.parse("2026-12-20T08:00:00Z");
        AuditLog a1 = ev("alice", "1.1.1.1", "SUCCESS", base);
        a1.setSessionId("sess-a");
        a1.setActorTeamId(7L);
        a1.setActorRole("USER");
        a1.setIpCountry("TR");
        a1.setIpCity("Istanbul");
        a1.setIpOrg("Org");
        a1.setIpReverseHost("host.example");
        a1.setUserAgent("UA-1");
        a1.setAnomalyFlags("OFF_HOURS");
        repo.save(a1);
        AuditLog a2 = ev("alice", "1.1.1.2", "SUCCESS", base.plusSeconds(60));     // aynı oturum, daha yeni
        a2.setSessionId("sess-a");
        repo.save(a2);
        AuditLog b1 = ev("bob", "2.2.2.2", "FAILURE", base.plusSeconds(5));
        b1.setFailureReason("BAD_CREDENTIALS");
        repo.save(b1);
        AuditLog b2 = ev("bob", "2.2.2.3", "SUCCESS", base.plusSeconds(10));
        b2.setSessionId("sess-b");
        repo.save(b2);
        AuditLog other = ev("bob", null, "SUCCESS", base.plusSeconds(15));
        other.setEventType("LOGOUT");                              // tür dışı
        other.setSessionId("sess-b");
        repo.save(other);
        repo.save(ev("carol", "3.3.3.3", "SUCCESS", base.minusSeconds(3600)));     // aralık dışı

        String since = ISO.format(base.minusSeconds(1));
        List<AuditLog> entities = repo.findLoginEventsSince(TYPES, since);
        List<Object[]> rows = repo.findLoginRowsSince(TYPES, since);
        assertThat(rows).hasSize(entities.size()).hasSize(4);
        for (int i = 0; i < rows.size(); i++) {
            AuditLog n = UserActivityService.loginRow(rows.get(i));
            AuditLog e = entities.get(i);
            assertThat(n).isNotNull();
            assertThat(n.getId()).isEqualTo(e.getId());
            assertThat(n.getEventTime()).isEqualTo(e.getEventTime());
            assertThat(n.getEventType()).isEqualTo(e.getEventType());
            assertThat(n.getActor()).isEqualTo(e.getActor());
            assertThat(n.getActorTeamId()).isEqualTo(e.getActorTeamId());
            assertThat(n.getActorRole()).isEqualTo(e.getActorRole());
            assertThat(n.getIpAddress()).isEqualTo(e.getIpAddress());
            assertThat(n.getIpCountry()).isEqualTo(e.getIpCountry());
            assertThat(n.getIpCity()).isEqualTo(e.getIpCity());
            assertThat(n.getIpOrg()).isEqualTo(e.getIpOrg());
            assertThat(n.getIpReverseHost()).isEqualTo(e.getIpReverseHost());
            assertThat(n.getUserAgent()).isEqualTo(e.getUserAgent());
            assertThat(n.getOutcome()).isEqualTo(e.getOutcome());
            assertThat(n.getFailureReason()).isEqualTo(e.getFailureReason());
            assertThat(n.getAnomalyFlags()).isEqualTo(e.getAnomalyFlags());
        }

        List<Object[]> sess = repo.findSessionLoginRows(List.of("alice", "bob"), List.of("sess-a", "sess-b"));
        List<String> keys = new ArrayList<>();
        for (Object[] r : sess) {
            AuditLog s = UserActivityService.sessionLoginRow(r);
            assertThat(s).isNotNull();
            keys.add(s.getActor() + "|" + s.getSessionId() + "|" + s.getIpAddress());
        }
        // yalnız LOGIN satırları (LOGOUT yok); aynı oturumun iki satırı da gelir, en yenisini servis seçer
        assertThat(keys).containsExactlyInAnyOrder("alice|sess-a|1.1.1.1", "alice|sess-a|1.1.1.2", "bob|sess-b|2.2.2.3");
        assertThat(repo.findSessionLoginRows(List.of("alice"), List.of("sess-x"))).isEmpty();
    }

    @Test
    @DisplayName("saat / dakika sayımı: SUBSTRING anahtarı × sonuç, aralık ve tür süzgeci gerçek sorguda")
    void groupedCountsQueries() {
        Instant base = Instant.parse("2026-12-20T20:30:15Z");
        repo.save(ev("alice", "1.1.1.1", "SUCCESS", base));
        repo.save(ev("bob", "2.2.2.2", "FAILURE", base.plusSeconds(10)));
        repo.save(ev("bob", "2.2.2.2", "FAILURE", base.plusSeconds(70)));
        repo.save(ev("carol", "3.3.3.3", "BLOCKED", base.plusSeconds(3600)));
        AuditLog other = ev("dave", null, "SUCCESS", base.plusSeconds(20));
        other.setEventType("USER_UPDATE");                       // tür dışı → sayılmaz
        repo.save(other);
        repo.save(ev("erin", null, "SUCCESS", base.plusSeconds(86_400)));   // aralık dışı

        String from = ISO.format(base.minusSeconds(60)), to = ISO.format(base.plusSeconds(7200));
        Map<String, Long> hour = asMap(repo.countLoginOutcomesByHourBetween(TYPES, from, to));
        assertThat(hour).containsOnly(
                Map.entry("2026-12-20T20|SUCCESS", 1L), Map.entry("2026-12-20T20|FAILURE", 2L),
                Map.entry("2026-12-20T21|BLOCKED", 1L));
        Map<String, Long> minute = asMap(repo.countLoginOutcomesByMinuteBetween(TYPES, from, to));
        assertThat(minute).containsOnly(
                Map.entry("2026-12-20T20:30|SUCCESS", 1L), Map.entry("2026-12-20T20:30|FAILURE", 1L),
                Map.entry("2026-12-20T20:31|FAILURE", 1L), Map.entry("2026-12-20T21:30|BLOCKED", 1L));
    }

    @Test
    @DisplayName("kişi sorguları: harf duyarsız aktör, yalnız tür + pencere, en yeni önce (eşitte büyük id), sınır, kesin sayımlar")
    void actorQueries() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AuditLog old = repo.save(ev("Bob", "9.9.9.9", "SUCCESS", now.minus(40, ChronoUnit.DAYS)));   // pencere dışı
        AuditLog b1 = repo.save(ev("bob", "1.1.1.1", "SUCCESS", now.minusSeconds(300)));
        AuditLog b2 = repo.save(ev("BOB", "1.1.1.1", "FAILURE", now.minusSeconds(100)));
        AuditLog b3 = repo.save(ev("bob", null, "BLOCKED", now.minusSeconds(100)));       // aynı saniye, daha büyük id
        AuditLog b4 = repo.save(ev("Bob", "2.2.2.2", "SUCCESS", now.minusSeconds(10)));
        repo.save(ev("alice", "3.3.3.3", "SUCCESS", now.minusSeconds(5)));
        AuditLog nonLogin = ev("bob", "4.4.4.4", "SUCCESS", now.minusSeconds(1));
        nonLogin.setEventType("USER_UPDATE");
        repo.save(nonLogin);
        String since = ISO.format(now.minus(30, ChronoUnit.DAYS));

        List<AuditLog> all = repo.findLoginEventsForActorSince(TYPES, since, "bob", 10);
        assertThat(all).extracting(AuditLog::getId).containsExactly(b4.getId(), b3.getId(), b2.getId(), b1.getId());
        assertThat(all).extracting(AuditLog::getId).doesNotContain(old.getId());
        assertThat(repo.findLoginEventsForActorSince(TYPES, since, "bob", 2)).extracting(AuditLog::getId)
                .containsExactly(b4.getId(), b3.getId());

        Map<String, Long> outcomes = new HashMap<>();
        for (Object[] r : repo.countLoginOutcomesForActorSince(TYPES, since, "bob")) {
            outcomes.put(String.valueOf(r[0]), ((Number) r[1]).longValue());
        }
        assertThat(outcomes).containsOnly(Map.entry("SUCCESS", 2L), Map.entry("FAILURE", 1L), Map.entry("BLOCKED", 1L));
        assertThat(repo.countDistinctIpsForActorSince(TYPES, since, "bob")).as("null IP sayılmaz").isEqualTo(2L);
        assertThat(repo.findLoginEventsForActorSince(TYPES, since, "nobody", 10)).isEmpty();
        assertThat(repo.countDistinctIpsForActorSince(TYPES, since, "nobody")).isZero();
    }

    @Test
    @DisplayName("getLoginSeries: gruplanmış sayılarla İstanbul gün / saat / dakika kovaları satır satır hesapla birebir aynı")
    @SuppressWarnings("unchecked")
    void seriesEqualsRowWiseOracle() {
        Random rnd = new Random(42);
        Instant to = Instant.parse("2026-12-22T23:59:00Z");
        Instant from = to.minus(3, ChronoUnit.DAYS);
        String[] outcomes = { "SUCCESS", "FAILURE", "BLOCKED", "SUCCESS" };
        List<AuditLog> saved = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            // İstanbul gün sınırına (UTC 21:00) yakın olaylar özellikle bol
            long offset = i % 3 == 0
                    ? Duration_seconds(from, Instant.parse("2026-12-20T21:00:00Z")) + rnd.nextInt(600) - 300
                    : (long) rnd.nextInt((int) Duration_seconds(from, to));
            saved.add(repo.save(ev("u" + (i % 7), "10.0.0." + (i % 5), outcomes[i % 4], from.plusSeconds(offset))));
        }
        UserActivityService svc = service();
        for (String g : List.of("day", "hour")) {
            Map<String, Object> res = svc.getLoginSeries(ISO.format(from), ISO.format(to), g);
            assertThat(res.get("granularity")).isEqualTo(g);
            List<Map<String, Object>> buckets = (List<Map<String, Object>>) res.get("buckets");
            Map<String, long[]> oracle = oracle(saved, from, to, g);
            long seen = 0;
            for (Map<String, Object> b : buckets) {
                long[] want = oracle.getOrDefault((String) b.get("ts"), new long[3]);
                assertThat(new long[] { ((Number) b.get("success")).longValue(), ((Number) b.get("failed")).longValue(),
                        ((Number) b.get("blocked")).longValue() }).as("%s %s", g, b.get("ts")).containsExactly(want);
                seen += want[0] + want[1] + want[2];
            }
            long inRange = saved.stream().filter(a -> {
                Instant t = Instant.parse(a.getEventTime() + "Z");
                return !t.isBefore(from) && !t.isAfter(to);
            }).count();
            assertThat(seen).as("aralıktaki her olay bir kovaya düşer (%s)", g).isEqualTo(inRange);
        }
        // Dakika: kısa aralık (kova sayısı sınırlı)
        Instant mFrom = Instant.parse("2026-12-20T20:55:00Z"), mTo = Instant.parse("2026-12-20T21:05:00Z");
        List<Map<String, Object>> mb = (List<Map<String, Object>>) svc.getLoginSeries(ISO.format(mFrom), ISO.format(mTo),
                "minute").get("buckets");
        Map<String, long[]> mOracle = oracle(saved, mFrom, mTo, "minute");
        for (Map<String, Object> b : mb) {
            long[] want = mOracle.getOrDefault((String) b.get("ts"), new long[3]);
            assertThat(((Number) b.get("total")).longValue()).as("minute %s", b.get("ts")).isEqualTo(want[0] + want[1] + want[2]);
        }
    }

    @Test
    @DisplayName("userTimeline: satır sınırı aşılınca truncated + toplamlar kesin; sınır içinde alan yok")
    @SuppressWarnings("unchecked")
    void timelineTruncatesButTotalsStayExact() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        int n = UserActivityService.TIMELINE_MAX_ROWS + 3;
        List<AuditLog> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rows.add(ev("big", "10.0." + (i % 50) + ".1", i % 10 == 0 ? "FAILURE" : "SUCCESS", now.minusSeconds(60L + i)));
        }
        for (AuditLog a : rows) repo.save(a);   // depo yalniz save() sunar (ekle-yalniz denetim kaydi)
        repo.save(ev("small", "1.1.1.1", "SUCCESS", now.minusSeconds(30)));

        Map<String, Object> big = service().userTimeline("BIG", 20);
        long failures = rows.stream().filter(a -> "FAILURE".equals(a.getOutcome())).count();
        assertThat(big).containsEntry("logins", (long) n - failures).containsEntry("failed", failures)
                .containsEntry("distinct_ips", 50L).containsEntry("truncated", true)
                .containsEntry("max_rows", UserActivityService.TIMELINE_MAX_ROWS);
        List<Map<String, Object>> events = (List<Map<String, Object>>) big.get("events");
        assertThat(events).hasSize(20);
        assertThat(events.get(0).get("time")).as("en yeni önce").isEqualTo(ISO.format(now.minusSeconds(60)));

        Map<String, Object> small = service().userTimeline("small", 20);
        assertThat(small).containsEntry("logins", 1L).containsEntry("failed", 0L).doesNotContainKey("truncated");
        assertThat((List<Object>) small.get("events")).hasSize(1);
    }

    private static long Duration_seconds(Instant a, Instant b) {
        return java.time.Duration.between(a, b).getSeconds();
    }

    /** Eski yöntem: her satırı İstanbul kovasına tek tek yerleştir (SUCCESS / BLOCKED / diğer). */
    private static Map<String, long[]> oracle(List<AuditLog> rows, Instant from, Instant to, String g) {
        Map<String, long[]> out = new HashMap<>();
        for (AuditLog a : rows) {
            Instant t = Instant.parse(a.getEventTime() + "Z");
            if (t.isBefore(from) || t.isAfter(to)) continue;
            ZonedDateTime z = t.atZone(IST);
            ZonedDateTime start = switch (g) {
                case "day" -> z.toLocalDate().atStartOfDay(IST);
                case "hour" -> z.truncatedTo(ChronoUnit.HOURS);
                default -> z.truncatedTo(ChronoUnit.MINUTES);
            };
            long[] c = out.computeIfAbsent(ISO.format(start.toInstant()), k -> new long[3]);
            int idx = "SUCCESS".equals(a.getOutcome()) ? 0 : "BLOCKED".equals(a.getOutcome()) ? 2 : 1;
            c[idx]++;
        }
        return out;
    }

    private static Map<String, Long> asMap(List<Object[]> rows) {
        Map<String, Long> m = new HashMap<>();
        for (Object[] r : rows) m.put(r[0] + "|" + r[1], ((Number) r[2]).longValue());
        return m;
    }
}
