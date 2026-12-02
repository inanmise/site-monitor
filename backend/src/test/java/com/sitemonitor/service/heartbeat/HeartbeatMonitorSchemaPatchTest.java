package com.sitemonitor.service.heartbeat;

import com.sitemonitor.it.MultiPodTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link HeartbeatMonitorSchemaPatch} — H2 tarafı: ifade indeksi ({@code ux_hbm_name_lower}) PostgreSQL'e özgüdür, H2'de hiçbir
 * ifade çalışmaz (yarışı denetleyicinin ad kilidi keser); türü okunamayan veritabanında bu açılışta hiçbir şey yapılmaz (asla
 * "PostgreSQL değil → bitti"); çift ad sorgusu taşınabilir; açılış dinleyicisi istisna fırlatmaz. PostgreSQL'de indeks:
 * {@code HeartbeatPostgresTest}.
 */
class HeartbeatMonitorSchemaPatchTest {

    MultiPodTestSupport mp;

    @BeforeEach
    void setUp() {
        mp = MultiPodTestSupport.create();
        mp.jdbc().execute("CREATE TABLE IF NOT EXISTS heartbeat_monitors (id BIGINT PRIMARY KEY, name VARCHAR(200) NOT NULL)");
    }

    @AfterEach
    void tearDown() {
        mp.close();
    }

    @Test
    @DisplayName("H2: yama hiçbir ifade çalıştırmaz; çift ad listesi taşınabilir SQL ile okunur")
    void h2DoesNothingAndDuplicatesQueryIsPortable() {
        JdbcTemplate jdbc = mp.jdbc();
        jdbc.update("INSERT INTO heartbeat_monitors (id, name) VALUES (1, 'Gece yedegi'), (2, 'GECE YEDEGI'), (3, 'Tekil')");
        HeartbeatMonitorSchemaPatch patch = new HeartbeatMonitorSchemaPatch(jdbc);
        assertThat(patch.apply()).isFalse();
        assertThat(patch.duplicates()).hasSize(1);
        jdbc.update("INSERT INTO heartbeat_monitors (id, name) VALUES (4, 'tekil')");
    }

    @Test
    @DisplayName("Tür okunamadı → bu açılışta atlanır, istisna yok, hiçbir ifade çalışmaz")
    void unknownDialectSkips() throws SQLException {
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("havuz dolu"));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.getDataSource()).thenReturn(ds);
        assertThat(new HeartbeatMonitorSchemaPatch(jdbc).apply()).isFalse();
        verify(jdbc, never()).execute(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("açılış dinleyicisi beklenmeyen hatada istisna fırlatmaz")
    void onReadyNeverThrows() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.getDataSource()).thenThrow(new IllegalStateException("x"));
        new HeartbeatMonitorSchemaPatch(jdbc).onReady();
    }

    @Test
    @DisplayName("DDL biçimi SchemaDdlGuard'ın tanıdığı koşullu biçimde ve ad sabitiyle aynı")
    void ddlShape() {
        assertThat(HeartbeatMonitorSchemaPatch.DDL).startsWith("CREATE UNIQUE INDEX IF NOT EXISTS ")
                .contains(HeartbeatMonitorSchemaPatch.NAME_INDEX).contains("LOWER(name)");
    }
}
