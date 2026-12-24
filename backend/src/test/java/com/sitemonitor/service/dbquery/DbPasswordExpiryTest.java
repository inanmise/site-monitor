package com.sitemonitor.service.dbquery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-A parola süresi okuması: her veritabanı türünün yanıtı → EXPIRES / NEVER / UNKNOWN; okuma hatası = bilinmiyor (null,
 * asla fırlatmaz); PostgreSQL'de kayıt noktası içinde (başarısız ifade işlemi bozmaz); eşik tablosu 14 / 3 / 1.
 */
class DbPasswordExpiryTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    @Test
    @DisplayName("PostgreSQL: satır yok / NULL → bilinmiyor; -1 (NULL ya da infinity) → süresiz; epoch → bitiş")
    void postgresMapping() {
        assertThat(DbPasswordExpiry.fromPostgres(false, null).state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
        assertThat(DbPasswordExpiry.fromPostgres(true, null).state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
        assertThat(DbPasswordExpiry.fromPostgres(true, -1L).state()).isEqualTo(DbPasswordExpiry.NEVER);
        DbPasswordExpiry.Result r = DbPasswordExpiry.fromPostgres(true, 1_800_000_000L);
        assertThat(r.state()).isEqualTo(DbPasswordExpiry.EXPIRES);
        assertThat(r.expiresAt()).isEqualTo(Instant.ofEpochSecond(1_800_000_000L));
        assertThat(DbPasswordExpiry.PG_SQL).contains("current_user").contains("rolvaliduntil").doesNotContain("rolpassword");
    }

    @Test
    @DisplayName("MSSQL: NULL → bilinmiyor; -1 → süresiz; n → İstanbul gün başı (gün içinde değişmez)")
    void mssqlMapping() {
        assertThat(DbPasswordExpiry.fromMssql(null, TODAY).state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
        assertThat(DbPasswordExpiry.fromMssql(-1, TODAY).state()).isEqualTo(DbPasswordExpiry.NEVER);
        DbPasswordExpiry.Result r = DbPasswordExpiry.fromMssql(5, TODAY);
        assertThat(r.state()).isEqualTo(DbPasswordExpiry.EXPIRES);
        assertThat(r.expiresAt()).isEqualTo(Instant.parse("2026-12-28T21:00:00Z"));
        assertThat(DbPasswordExpiry.fromMssql(0, TODAY).expiresAt()).isEqualTo(Instant.parse("2026-12-23T21:00:00Z"));
        assertThat(DbPasswordExpiry.MSSQL_SQL).contains("SUSER_SNAME()").contains("DaysUntilExpiration");
    }

    @Test
    @DisplayName("Oracle: satır yok → bilinmiyor; NULL tarih → süresiz; tarih İstanbul saati sayılır")
    void oracleMapping() {
        assertThat(DbPasswordExpiry.fromOracle(false, null).state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
        assertThat(DbPasswordExpiry.fromOracle(true, null).state()).isEqualTo(DbPasswordExpiry.NEVER);
        DbPasswordExpiry.Result r = DbPasswordExpiry.fromOracle(true, LocalDateTime.of(2027, 1, 10, 9, 0));
        assertThat(r.expiresAt()).isEqualTo(Instant.parse("2027-01-10T06:00:00Z"));
        assertThat(DbPasswordExpiry.ORACLE_SQL).isEqualTo("SELECT expiry_date FROM user_users");
    }

    @Test
    @DisplayName("read: her tür kendi sistem sorgusunu zaman aşımıyla çalıştırır, satır döndürmez")
    void readRunsTheSystemQuery() throws Exception {
        Connection c = mock(Connection.class);
        Statement st = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.createStatement()).thenReturn(st);
        when(st.executeQuery(DbPasswordExpiry.MSSQL_SQL)).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(10);
        when(rs.wasNull()).thenReturn(false);
        DbPasswordExpiry.Result r = DbPasswordExpiry.read(c, DbType.MSSQL, TODAY);
        assertThat(r.state()).isEqualTo(DbPasswordExpiry.EXPIRES);
        assertThat(DbPasswordExpiry.daysLeft(r.expiresAt(), Instant.parse("2026-12-24T08:00:00Z"))).isEqualTo(10);
        verify(st).setQueryTimeout(DbQueryRunner.SETUP_TIMEOUT_SECONDS);
        verify(st).setMaxRows(1);
        verify(c, never()).setSavepoint();

        Connection pg = mock(Connection.class);
        Statement pst = mock(Statement.class);
        ResultSet prs = mock(ResultSet.class);
        Savepoint sp = mock(Savepoint.class);
        when(pg.setSavepoint()).thenReturn(sp);
        when(pg.createStatement()).thenReturn(pst);
        when(pst.executeQuery(DbPasswordExpiry.PG_SQL)).thenReturn(prs);
        when(prs.next()).thenReturn(true);
        when(prs.getLong(1)).thenReturn(-1L);
        assertThat(DbPasswordExpiry.read(pg, DbType.POSTGRESQL, TODAY).state()).isEqualTo(DbPasswordExpiry.NEVER);
        verify(pg).releaseSavepoint(sp);

        Connection ora = mock(Connection.class);
        Statement ost = mock(Statement.class);
        ResultSet ors = mock(ResultSet.class);
        when(ora.createStatement()).thenReturn(ost);
        when(ost.executeQuery(DbPasswordExpiry.ORACLE_SQL)).thenReturn(ors);
        when(ors.next()).thenReturn(false);
        assertThat(DbPasswordExpiry.read(ora, DbType.ORACLE, TODAY).state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
    }

    @Test
    @DisplayName("read hatası = null (bilinmiyor), asla fırlatmaz; PostgreSQL kayıt noktasına geri döner")
    void readFailureIsUnknown() throws Exception {
        Connection pg = mock(Connection.class);
        Statement st = mock(Statement.class);
        Savepoint sp = mock(Savepoint.class);
        when(pg.setSavepoint()).thenReturn(sp);
        when(pg.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenThrow(new SQLException("permission denied for pg_roles", "42501"));
        assertThat(DbPasswordExpiry.read(pg, DbType.POSTGRESQL, TODAY)).isNull();
        verify(pg).rollback(sp);
        assertThat(DbPasswordExpiry.read(null, DbType.POSTGRESQL, TODAY)).isNull();
        assertThat(DbPasswordExpiry.read(pg, null, TODAY)).isNull();
    }

    @Test
    @DisplayName("eşik tablosu: ≤1 (geçmiş dahil) → 1, ≤3 → 3, ≤14 → 14, üstü / bilinmiyor → null")
    void thresholds() {
        assertThat(DbPasswordExpiry.threshold(null)).isNull();
        assertThat(DbPasswordExpiry.threshold(-4L)).isEqualTo(1);
        assertThat(DbPasswordExpiry.threshold(0L)).isEqualTo(1);
        assertThat(DbPasswordExpiry.threshold(1L)).isEqualTo(1);
        assertThat(DbPasswordExpiry.threshold(2L)).isEqualTo(3);
        assertThat(DbPasswordExpiry.threshold(3L)).isEqualTo(3);
        assertThat(DbPasswordExpiry.threshold(4L)).isEqualTo(14);
        assertThat(DbPasswordExpiry.threshold(14L)).isEqualTo(14);
        assertThat(DbPasswordExpiry.threshold(15L)).isNull();
    }

    @Test
    @DisplayName("API biçimi: durum + bitiş (UTC) + kalan İstanbul günü; okunamadıysa null")
    void apiShape() {
        assertThat(DbPasswordExpiry.toApi(null, Instant.now())).isNull();
        Map<String, Object> m = DbPasswordExpiry.toApi(
                new DbPasswordExpiry.Result(DbPasswordExpiry.EXPIRES, Instant.parse("2026-12-26T22:30:00Z")),
                Instant.parse("2026-12-24T21:30:00Z"));
        assertThat(m).containsEntry("state", DbPasswordExpiry.EXPIRES).containsEntry("expires_at", "2026-12-26T22:30:00")
                .containsEntry("days_left", 2L);
        assertThat(DbPasswordExpiry.toApi(DbPasswordExpiry.Result.NEVER_RESULT, Instant.now()))
                .containsEntry("state", DbPasswordExpiry.NEVER).containsEntry("days_left", null);
    }
}
