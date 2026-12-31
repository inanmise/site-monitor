package com.sitemonitor.service.dbquery;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Bağlantı hesabının KENDİ parolasının son kullanma tarihi (2026-12-24, V-A). Yalnız hesabın kendi satırını okuyan,
 * ek yetki gerektirmeyen SİSTEM sorguları — kullanıcı SQL'i yolundan geçmez, satır döndürmez, arayüze yalnız tarih gider:
 *
 * <ul>
 *   <li>PostgreSQL: {@code pg_catalog.pg_roles.rolvaliduntil} ({@code current_user}; herkes okur, parola sütunu maskeli).
 *       NULL ya da {@code infinity} = süresiz.</li>
 *   <li>MSSQL: {@code LOGINPROPERTY(SUSER_SNAME(), 'DaysUntilExpiration')} — gün; -1 = süresiz (Windows politikası), NULL =
 *       bilinmiyor (CHECK_EXPIRATION kapalı ya da Windows / AD girişi). Gün sayısı İstanbul gününe çevrilir (gün başı), ki
 *       bitiş değeri günden güne kaymasın (bildirim "bitiş değeri başına bir kez").</li>
 *   <li>Oracle: {@code user_users.expiry_date} — NULL = süresiz. DATE saat dilimi taşımaz; İstanbul saati sayılır (eşikler gün
 *       ölçeğinde, birkaç saatlik fark önemsiz).</li>
 *   <li>MySQL / MariaDB (2026-12-25, V-B): bitiş tarihi {@code mysql.user.password_last_changed} + ömür gerektirir; o tablo
 *       ek yetki ister (salt-okur hesapta yoktur). Tahmin yürütülmez: her zaman {@link #UNKNOWN} — sorgu gönderilmez.</li>
 * </ul>
 *
 * Okuma hatası = bilinmiyor (null) — hiçbir zaman çalıştırmayı / denemeyi engellemez. PostgreSQL'de başarısız ifade işlemi
 * bozmasın diye kayıt noktası içinde. Her ifade {@link DbQueryRunner#SETUP_TIMEOUT_SECONDS} sn zaman aşımlı.
 */
public final class DbPasswordExpiry {

    public static final String EXPIRES = "EXPIRES", NEVER = "NEVER", UNKNOWN = "UNKNOWN";
    static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    static final String PG_SQL = "SELECT CASE WHEN rolvaliduntil IS NULL OR rolvaliduntil = 'infinity'::timestamptz THEN -1 "
            + "ELSE CAST(EXTRACT(EPOCH FROM rolvaliduntil) AS bigint) END FROM pg_catalog.pg_roles WHERE rolname = current_user";
    static final String MSSQL_SQL = "SELECT CAST(LOGINPROPERTY(SUSER_SNAME(), 'DaysUntilExpiration') AS INT)";
    static final String ORACLE_SQL = "SELECT expiry_date FROM user_users";

    private DbPasswordExpiry() {}

    /** @param state {@link #EXPIRES} | {@link #NEVER} | {@link #UNKNOWN}; {@code expiresAt} yalnız EXPIRES'ta dolu. */
    public record Result(String state, Instant expiresAt) {
        public static final Result UNKNOWN_RESULT = new Result(UNKNOWN, null);
        public static final Result NEVER_RESULT = new Result(NEVER, null);
    }

    /** PostgreSQL yanıtı: satır yok → bilinmiyor; -1 → süresiz; aksi epoch saniye. */
    static Result fromPostgres(boolean rowFound, Long epochSeconds) {
        if (!rowFound || epochSeconds == null) return Result.UNKNOWN_RESULT;
        if (epochSeconds < 0) return Result.NEVER_RESULT;
        return new Result(EXPIRES, Instant.ofEpochSecond(epochSeconds));
    }

    /** MSSQL yanıtı: null → bilinmiyor; -1 → süresiz; n ≥ 0 → bugünden n gün sonrası (İstanbul gün başı). */
    static Result fromMssql(Integer days, LocalDate today) {
        if (days == null) return Result.UNKNOWN_RESULT;
        if (days < 0) return Result.NEVER_RESULT;
        LocalDate d = (today == null ? LocalDate.now(ORG_ZONE) : today).plusDays(Math.min(days, 36_500));
        return new Result(EXPIRES, d.atStartOfDay(ORG_ZONE).toInstant());
    }

    /** Oracle yanıtı: satır yok → bilinmiyor; null tarih → süresiz. */
    static Result fromOracle(boolean rowFound, LocalDateTime expiry) {
        if (!rowFound) return Result.UNKNOWN_RESULT;
        if (expiry == null) return Result.NEVER_RESULT;
        return new Result(EXPIRES, expiry.atZone(ORG_ZONE).toInstant());
    }

    /** Hesabın parola bitişini okur; okunamazsa null (bilinmiyor — çağıran yazmaz). Asla fırlatmaz. */
    static Result read(Connection c, DbType type, LocalDate today) {
        if (c == null || type == null) return null;
        // Ek yetki olmadan okunamaz → bilinmiyor (sorgu yok, oturum etkilenmez)
        if (type == DbType.MYSQL) return Result.UNKNOWN_RESULT;
        java.sql.Savepoint sp = null;
        boolean ok = false;
        try {
            if (type == DbType.POSTGRESQL) sp = c.setSavepoint();
            String sql = switch (type) {
                case POSTGRESQL -> PG_SQL;
                case MSSQL -> MSSQL_SQL;
                case ORACLE -> ORACLE_SQL;
                case MYSQL -> throw new IllegalStateException("MySQL parola bitişi okunmaz");
            };
            try (Statement st = c.createStatement()) {
                st.setEscapeProcessing(false);
                st.setQueryTimeout(DbQueryRunner.SETUP_TIMEOUT_SECONDS);
                st.setMaxRows(1);
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean row = rs.next();
                    Result r = switch (type) {
                        case POSTGRESQL -> {
                            long v = row ? rs.getLong(1) : 0L;
                            yield fromPostgres(row, row && !rs.wasNull() ? v : null);
                        }
                        case MSSQL -> {
                            if (!row) yield Result.UNKNOWN_RESULT;
                            int v = rs.getInt(1);
                            yield fromMssql(rs.wasNull() ? null : v, today);
                        }
                        case ORACLE -> fromOracle(row, row ? rs.getObject(1, LocalDateTime.class) : null);
                        case MYSQL -> Result.UNKNOWN_RESULT;
                    };
                    ok = true;
                    return r;
                }
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (sp != null) {
                try {
                    if (ok) c.releaseSavepoint(sp);
                    else c.rollback(sp);
                } catch (Throwable ignored) {
                    // oturum kapanınca kayıt noktası da gider
                }
            }
        }
    }

    /** Bitişe kalan İstanbul takvim günü (geçmişse ≤ 0); null giriş → null. */
    public static Long daysLeft(Instant expiresAt, Instant now) {
        if (expiresAt == null || now == null) return null;
        LocalDate a = now.atZone(ORG_ZONE).toLocalDate(), b = expiresAt.atZone(ORG_ZONE).toLocalDate();
        return java.time.temporal.ChronoUnit.DAYS.between(a, b);
    }

    /** API biçimi ({@code state}, {@code expires_at}, {@code days_left}); okunamadıysa (null) null. */
    public static java.util.Map<String, Object> toApi(Result r, Instant now) {
        if (r == null) return null;
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("state", r.state());
        m.put("expires_at", r.expiresAt() == null ? null
                : java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC)
                        .format(r.expiresAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
        m.put("days_left", daysLeft(r.expiresAt(), now));
        return m;
    }

    /** Bildirim eşiği (14 / 3 / 1 gün): kalan gün ≤ 1 (geçmiş dahil) → 1; ≤ 3 → 3; ≤ 14 → 14; aksi null. */
    public static Integer threshold(Long daysLeft) {
        if (daysLeft == null) return null;
        if (daysLeft <= 1) return 1;
        if (daysLeft <= 3) return 3;
        if (daysLeft <= 14) return 14;
        return null;
    }
}
