package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatRejection;
import com.sitemonitor.repository.HeartbeatRejectionRepository;
import com.sitemonitor.service.checks.DbClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ret kaydı yazıcısı: kaynak adresi normalleştirme (geçersiz adres tek "bilinmiyor" anahtarına düşer), izleme ve pod başına
 * dakikalık yazım bütçeleri, bilinmeyen kimlikte okuma bütçesi.
 */
class HeartbeatRejectionRecorderTest {

    private static final String R = HeartbeatRejectionRecorder.REASON_KEY_INVALID;

    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private HeartbeatRejectionRepository repo;
    private HeartbeatRejectionRecorder rec;

    @BeforeEach
    void setUp() {
        repo = mock(HeartbeatRejectionRepository.class);
        when(repo.cutoffId(anyLong(), anyInt())).thenReturn(List.of());
        DbClock db = new DbClock() {
            @Override
            public long nowMs() {
                return now.get();
            }

            @Override
            public boolean stale() {
                return false;
            }
        };
        rec = new HeartbeatRejectionRecorder(repo, new HeartbeatClock(db));
    }

    @Test
    void normalizeIp_rules() {
        assertThat(HeartbeatRejectionRecorder.normalizeIp("10.1.2.3")).isEqualTo("10.1.2.3");
        assertThat(HeartbeatRejectionRecorder.normalizeIp(" 10.1.2.3 ")).isEqualTo("10.1.2.3");
        assertThat(HeartbeatRejectionRecorder.normalizeIp("2001:DB8::1")).isEqualTo("2001:db8::1");
        assertThat(HeartbeatRejectionRecorder.normalizeIp("::ffff:10.0.0.1")).isEqualTo("::ffff:10.0.0.1");
        assertThat(HeartbeatRejectionRecorder.normalizeIp("::1")).isEqualTo("::1");
        for (String bad : new String[]{null, "", "   ", "abc", "1.2.3", "1.2.3.4.5", "256.1.1.1", "1..2.3",
                "fe80::1%eth0", "1:2:3:4:5:6:7:8:9", "::ffff:999.0.0.1", "10.0.0.1:443", "[::1]",
                "1".repeat(46), "evil.example.com"}) {
            assertThat(HeartbeatRejectionRecorder.normalizeIp(bad)).as(String.valueOf(bad)).isNull();
        }
    }

    @Test
    void invalidAddressesShareOneUnknownKeyPerMinute() {
        for (String bad : new String[]{"abc", "1.2.3", "256.1.1.1", "fe80::1%eth0", "", "x".repeat(60)}) {
            rec.rejectedKnown(7L, R, "success", bad, "curl/8", null);
        }
        ArgumentCaptor<HeartbeatRejection> saved = ArgumentCaptor.forClass(HeartbeatRejection.class);
        verify(repo, times(1)).save(saved.capture());
        assertThat(saved.getValue().getSourceIp()).isNull();
        assertThat(saved.getValue().getMonitorId()).isEqualTo(7L);

        now.addAndGet(HeartbeatRejectionRecorder.DEDUPE_MS);
        rec.rejectedKnown(7L, R, "success", "still-bad", "curl/8", null);
        verify(repo, times(2)).save(any(HeartbeatRejection.class));
    }

    @Test
    void storedAddressIsNormalized() {
        rec.rejectedKnown(3L, R, "fail", "2001:DB8::AB", null, null);
        ArgumentCaptor<HeartbeatRejection> saved = ArgumentCaptor.forClass(HeartbeatRejection.class);
        verify(repo).save(saved.capture());
        assertThat(saved.getValue().getSourceIp()).isEqualTo("2001:db8::ab");
        assertThat(saved.getValue().getReason()).isEqualTo(R);
        assertThat(saved.getValue().getRejectedMs()).isEqualTo(now.get());
    }

    @Test
    void monitorBudgetCapsDistinctSourcesPerMinute() {
        int cap = HeartbeatRejectionRecorder.MONITOR_WRITES_PER_MINUTE;
        for (int i = 1; i <= cap + 5; i++) {
            rec.rejectedKnown(9L, R, "success", "10.0.0." + i, null, null);
        }
        verify(repo, times(cap)).save(any(HeartbeatRejection.class));

        // Başka bir izlemenin bütçesi ayrı.
        rec.rejectedKnown(10L, R, "success", "10.0.0.1", null, null);
        verify(repo, times(cap + 1)).save(any(HeartbeatRejection.class));

        // Pencere geçince yeniden açılır.
        now.addAndGet(HeartbeatRejectionRecorder.BUDGET_WINDOW_MS);
        rec.rejectedKnown(9L, R, "success", "10.0.1.1", null, null);
        verify(repo, times(cap + 2)).save(any(HeartbeatRejection.class));
    }

    @Test
    void clockGoingBackResetsTheBudget() {
        int cap = HeartbeatRejectionRecorder.MONITOR_WRITES_PER_MINUTE;
        for (int i = 1; i <= cap; i++) rec.rejectedKnown(4L, R, "success", "10.0.2." + i, null, null);
        verify(repo, times(cap)).save(any(HeartbeatRejection.class));
        rec.rejectedKnown(4L, R, "success", "10.0.2.200", null, null);
        verify(repo, times(cap)).save(any(HeartbeatRejection.class));

        now.addAndGet(-5_000L);
        rec.rejectedKnown(4L, R, "success", "10.0.2.201", null, null);
        verify(repo, times(cap + 1)).save(any(HeartbeatRejection.class));
    }

    @Test
    void podBudgetStopsLookupOfUnknownIds() {
        int pod = HeartbeatRejectionRecorder.POD_WRITES_PER_MINUTE;
        for (long id = 1; id <= pod; id++) rec.rejectedKnown(id, R, "success", "10.9.0.1", null, null);
        verify(repo, times(pod)).save(any(HeartbeatRejection.class));

        AtomicInteger lookups = new AtomicInteger();
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.9.0.2", null, null, pid -> {
                    lookups.incrementAndGet();
                    return 999L;
                });
        assertThat(lookups.get()).isZero();
        verify(repo, times(pod)).save(any(HeartbeatRejection.class));

        now.addAndGet(HeartbeatRejectionRecorder.BUDGET_WINDOW_MS);
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.9.0.2", null, null, pid -> {
                    lookups.incrementAndGet();
                    return 999L;
                });
        assertThat(lookups.get()).isEqualTo(1);
        verify(repo, times(pod + 1)).save(any(HeartbeatRejection.class));
    }

    @Test
    void unknownPublicIdWritesNothing() {
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.1.1.1", null, null, pid -> null);
        verify(repo, never()).save(any(HeartbeatRejection.class));
    }

    @Test
    void unknownPublicIdLeavesNoDedupeStamp() {
        // Bilinmeyen kimlik damga bırakmaz: aynı kimlik dakika içinde izlemeye bağlanırsa ret yine yazılır.
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.1.1.1", null, null, pid -> null);
        assertThat(rec.dedupeSize()).isZero();
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.1.1.1", null, null, pid -> 42L);
        ArgumentCaptor<HeartbeatRejection> saved = ArgumentCaptor.forClass(HeartbeatRejection.class);
        verify(repo).save(saved.capture());
        assertThat(saved.getValue().getMonitorId()).isEqualTo(42L);
        assertThat(rec.dedupeSize()).isEqualTo(1);

        // İkinci kez aynı dakikada: damga var, okuma bile yapılmaz.
        AtomicInteger lookups = new AtomicInteger();
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", HeartbeatRejectionRecorder.REASON_KEY_MISSING,
                "success", "10.1.1.1", null, null, pid -> {
                    lookups.incrementAndGet();
                    return 42L;
                });
        assertThat(lookups.get()).isZero();
        verify(repo, times(1)).save(any(HeartbeatRejection.class));
    }

    @Test
    void jdbcWritePathCarriesQueryTimeout() {
        javax.sql.DataSource ds = mock(javax.sql.DataSource.class);
        rec.setJdbcTemplate(new org.springframework.jdbc.core.JdbcTemplate(ds));
        assertThat(rec.writeJdbc()).isNotNull();
        assertThat(rec.writeJdbc().getQueryTimeout())
                .isEqualTo(HeartbeatRejectionRecorder.WRITE_TIMEOUT_SECONDS)
                .isPositive();
        // Şablon yoksa depo yoluna döner.
        rec.setJdbcTemplate(null);
        assertThat(rec.writeJdbc()).isNull();
    }

    @Test
    void jdbcWritePathIsUsedInsteadOfRepositorySave() {
        org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(jdbc.getDataSource()).thenReturn(null); // sahte şablon: olduğu gibi kullanılır
        rec.setJdbcTemplate(jdbc);
        rec.rejectedKnown(11L, R, "success", "10.2.2.2", "curl/8", null);
        verify(jdbc).update(org.mockito.ArgumentMatchers.eq(HeartbeatRejectionRecorder.SQL_INSERT),
                org.mockito.ArgumentMatchers.any(Object[].class));
        verify(repo, never()).save(any(HeartbeatRejection.class));
    }

    @Test
    void invalidInputsAreIgnored() {
        AtomicInteger lookups = new AtomicInteger();
        rec.rejectedKnown(null, R, "success", "10.1.1.1", null, null);
        rec.rejectedKnown(5L, "NOT_A_REASON", "success", "10.1.1.1", null, null);
        rec.rejectedByPublicId("bad id!", R, "success", "10.1.1.1", null, null, pid -> {
            lookups.incrementAndGet();
            return 1L;
        });
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", "NOT_A_REASON", "success", "10.1.1.1", null, null, pid -> {
            lookups.incrementAndGet();
            return 1L;
        });
        rec.rejectedByPublicId("hb_abcdefghijklmnopqrstuv", R, "success", "10.1.1.1", null, null, null);
        assertThat(lookups.get()).isZero();
        verify(repo, never()).save(any(HeartbeatRejection.class));
    }

    @Test
    void repositoryFailureIsSwallowed() {
        when(repo.save(any(HeartbeatRejection.class))).thenThrow(new IllegalStateException("db down"));
        rec.rejectedKnown(6L, R, "success", "10.1.1.1", null, null);
        verify(repo).save(any(HeartbeatRejection.class));
    }
}
