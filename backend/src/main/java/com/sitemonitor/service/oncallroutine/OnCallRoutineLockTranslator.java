package com.sitemonitor.service.oncallroutine;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SQLExceptionTranslator;

import java.sql.SQLException;

/**
 * Kilit hatalarını tanıyan SQL hata çevirici (inceleme 2026-12-24). Spring JDBC'nin varsayılanı (kullanıcı
 * {@code sql-error-codes.xml} dosyası yokken {@code SQLExceptionSubclassTranslator} → yedek
 * {@code SQLStateSQLExceptionTranslator}) PostgreSQL'in 55 sınıfını tanımaz: {@code lock_timeout} aşımı (55P03) çevrilmeden
 * {@code UncategorizedSQLException} olur ve {@code GlobalExceptionHandler} onu 500 {@code DATA_ACCESS_ERROR} + ERROR yığınıyla
 * yanıtlardı. Bu çevirici 55P03'ü {@link CannotAcquireLockException}'a, kilitlenme (40P01) ve serileştirme hatasını (40001)
 * {@link PessimisticLockingFailureException}'a çevirir → 503 {@code LOCK_CONFLICT} + {@code Retry-After}. Diğer her durum
 * asıl çeviriciye bırakılır (davranış aynı). (JPA / Hibernate yolu 55P03'ü zaten kendisi çevirir.)
 */
public final class OnCallRoutineLockTranslator implements SQLExceptionTranslator {

    /** {@code getNextException} zinciri tavanı (toplu ifade hataları) — döngülü zincir sonsuza dek dönmez. */
    static final int MAX_DEPTH = 8;

    private final SQLExceptionTranslator base;

    public OnCallRoutineLockTranslator(SQLExceptionTranslator base) {
        this.base = base;
    }

    /**
     * Aynı veri kaynağı üzerinde {@code seconds} sorgu sınırlı, kilit hatalarını tanıyan KENDİ şablonu. Paylaşılan şablona
     * dokunulmaz; veri kaynağı yoksa (sahte şablon) şablon olduğu gibi döner (çevirici de değiştirilmez).
     */
    public static JdbcTemplate template(JdbcTemplate base, int seconds) {
        JdbcTemplate t = com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(base, seconds);
        if (t == null || t == base) return t;
        SQLExceptionTranslator current = t.getExceptionTranslator();
        if (!(current instanceof OnCallRoutineLockTranslator)) t.setExceptionTranslator(new OnCallRoutineLockTranslator(current));
        return t;
    }

    @Override
    public DataAccessException translate(String task, String sql, SQLException ex) {
        String state = sqlState(ex);
        if ("55P03".equals(state)) return new CannotAcquireLockException(message(task, sql, ex), ex);
        if ("40P01".equals(state) || "40001".equals(state)) {
            return new PessimisticLockingFailureException(message(task, sql, ex), ex);
        }
        return base == null ? null : base.translate(task, sql, ex);
    }

    /** İlk boş olmayan SQLState (toplu ifadede {@code getNextException} zincirinden, {@link #MAX_DEPTH} adım). */
    static String sqlState(SQLException ex) {
        SQLException cur = ex;
        for (int i = 0; cur != null && i < MAX_DEPTH; i++) {
            String s = cur.getSQLState();
            if (s != null && !s.isBlank()) return s;
            SQLException next = cur.getNextException();
            if (next == cur) break;
            cur = next;
        }
        return null;
    }

    private static String message(String task, String sql, SQLException ex) {
        return (task == null ? "" : task + "; ") + (sql == null ? "" : "SQL [" + sql + "]; ") + ex.getMessage();
    }
}
