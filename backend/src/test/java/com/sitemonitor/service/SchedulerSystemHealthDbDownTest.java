package com.sitemonitor.service;

import com.sitemonitor.repository.CertificateInventoryRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Sistem Sağlığı yükü veritabanı düşükken (2026-12-24): eskiden yöntem {@code @Transactional(readOnly = true)} idi —
 * transaction açılışı havuzdan bağlantı istediği için DB / havuz yokken tüm {@code /api/admin/system} 503 oluyor, bellekteki
 * parçalar (JVM, havuz, görev kuyruğu) de kayboluyordu; {@code countByActiveTrue} de yakalanmıyordu. Artık her parça kendi
 * hatasını yazar ve hata metni yerine yalnız istisna sınıfı döner (sunucu / SQL ayrıntısı istemciye gitmez).
 */
class SchedulerSystemHealthDbDownTest {

    private static final String SECRET = "jdbc:postgresql://db.internal:5432/sitemonitor password=hunter2";

    @Test
    @DisplayName("getSystemHealth yöntem düzeyinde transaction açmaz")
    void noMethodLevelTransaction() throws Exception {
        assertThat(SchedulerService.class.getMethod("getSystemHealth").isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(SchedulerService.class.getMethod("getStatus").isAnnotationPresent(Transactional.class)).isFalse();
    }

    @Test
    @DisplayName("DB düşük: bellek / havuz / görev kuyruğu yine döner; okunamayan parçalar yalnız istisna sınıfı taşır")
    @SuppressWarnings("unchecked")
    void databaseDownStillReturnsInMemoryParts() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class, i -> {
            if (i.getMethod().getDeclaringClass() == Object.class) return org.mockito.Mockito.RETURNS_DEFAULTS.answer(i);
            throw new CannotGetJdbcConnectionException(SECRET);
        });
        CertificateInventoryRepository inventory = mock(CertificateInventoryRepository.class);
        when(inventory.countByActiveTrue()).thenThrow(new CannotGetJdbcConnectionException(SECRET));
        WeeklyAvailabilityReportService weekly = mock(WeeklyAvailabilityReportService.class);
        when(weekly.schedulerHealth()).thenThrow(new DataAccessResourceFailureException(SECRET));
        HikariDataSource ds = mock(HikariDataSource.class);
        HikariPoolMXBean pool = mock(HikariPoolMXBean.class);
        when(ds.getHikariPoolMXBean()).thenReturn(pool);
        when(pool.getActiveConnections()).thenReturn(10);
        when(pool.getTotalConnections()).thenReturn(10);
        when(pool.getThreadsAwaitingConnection()).thenReturn(7);
        when(ds.getMaximumPoolSize()).thenReturn(10);

        SchedulerService s = build(Map.of(JdbcTemplate.class, jdbc, CertificateInventoryRepository.class, inventory,
                WeeklyAvailabilityReportService.class, weekly, javax.sql.DataSource.class, ds));
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(1);
        exec.setMaxPoolSize(2);
        exec.setQueueCapacity(5);
        exec.initialize();
        try {
            ReflectionTestUtils.setField(s, "certCheckExecutor", exec);

            Map<String, Object> h = s.getSystemHealth();

            assertThat((Map<String, Object>) h.get("memory")).containsKeys("used_mb", "max_mb", "used_pct");
            assertThat((Map<String, Object>) h.get("pool")).containsEntry("waiting", 7).containsEntry("max_size", 10);
            assertThat((Map<String, Object>) h.get("executor_pool")).containsEntry("max_pool_size", 2)
                    .containsEntry("queue_capacity", 5);
            Map<String, Object> sched = (Map<String, Object>) h.get("scheduler");
            assertThat(sched).containsEntry("active_domains", null)
                    .containsEntry("active_domains_error", "CannotGetJdbcConnectionException")
                    .containsEntry("status_source", "local");
            assertThat((Map<String, Object>) h.get("lock")).containsEntry("error", "CannotGetJdbcConnectionException");
            assertThat((Map<String, Object>) h.get("weekly_availability"))
                    .containsExactly(Map.entry("error", "DataAccessResourceFailureException"));
            assertThat(h.toString()).as("istisna metni (sunucu adresi, parola) yanıta girmez")
                    .doesNotContain("db.internal").doesNotContain("hunter2");

            Map<String, Object> status = s.getStatus();
            assertThat(status).containsEntry("active_domains", null)
                    .containsEntry("active_domains_error", "CannotGetJdbcConnectionException");
        } finally {
            exec.shutdown();
        }
    }

    @Test
    @DisplayName("havuz ve görev kuyruğu okunamazsa: parça yalnız istisna sınıfı (eskiden Map.of ile null mesaj NPE'ydi)")
    @SuppressWarnings("unchecked")
    void poolAndExecutorFailuresCarryClassOnly() throws Exception {
        HikariDataSource ds = mock(HikariDataSource.class);
        when(ds.getHikariPoolMXBean()).thenThrow(new IllegalStateException());   // mesajsız istisna
        ThreadPoolTaskExecutor exec = mock(ThreadPoolTaskExecutor.class);
        when(exec.getQueueSize()).thenThrow(new IllegalStateException(SECRET));
        SchedulerService s = build(Map.of(javax.sql.DataSource.class, ds));
        ReflectionTestUtils.setField(s, "certCheckExecutor", exec);

        Map<String, Object> h = s.getSystemHealth();

        assertThat((Map<String, Object>) h.get("pool")).containsExactly(Map.entry("error", "IllegalStateException"));
        assertThat((Map<String, Object>) h.get("executor_pool")).containsExactly(Map.entry("error", "IllegalStateException"));
        assertThat(h.toString()).doesNotContain("hunter2");
    }

    /** Lombok kurucusunu yansımayla, verilmeyen her bağımlılık için Mockito taklidiyle kurar. */
    private static SchedulerService build(Map<Class<?>, Object> overrides) throws Exception {
        Constructor<?> c = Arrays.stream(SchedulerService.class.getConstructors())
                .max(Comparator.comparingInt(Constructor::getParameterCount)).orElseThrow();
        Class<?>[] types = c.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Object o = overrides.get(types[i]);
            args[i] = o != null ? o : mock(types[i]);
        }
        return (SchedulerService) c.newInstance(args);
    }
}
