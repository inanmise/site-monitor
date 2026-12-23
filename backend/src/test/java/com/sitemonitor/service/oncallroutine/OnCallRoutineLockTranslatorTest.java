package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kilit hatalarını tanıyan çevirici (inceleme 2026-12-24): Spring'in varsayılan çeviricisi PostgreSQL 55P03'ü (lock_timeout
 * aşımı) tanımaz → {@code UncategorizedSQLException} → 500 DATA_ACCESS_ERROR. Nöbet rutini deposu bu çeviriciyle 55P03'ü
 * {@code CannotAcquireLockException}'a (→ 503 LOCK_CONFLICT) çevirir; diğer hatalar eskisi gibi.
 */
class OnCallRoutineLockTranslatorTest {

    private static final String SQL = "SELECT id FROM oncall_routine_days WHERE team_id = ? AND routine_day = ? FOR UPDATE";

    private static OnCallRoutineLockTranslator translator() {
        return new OnCallRoutineLockTranslator(new SQLExceptionSubclassTranslator());
    }

    @Test
    @DisplayName("kanıt: Spring'in varsayılan çeviricisi 55P03'ü kilit hatasına çevirmez (500 yolu)")
    void springDefaultDoesNotKnow55P03() {
        DataAccessException d = new SQLExceptionSubclassTranslator()
                .translate("lockDay", SQL, new SQLException("ERROR: canceling statement due to lock timeout", "55P03"));
        assertThat(d == null || !(d instanceof PessimisticLockingFailureException)).isTrue();
        // JdbcTemplate null'ı UncategorizedSQLException'a sarar → GlobalExceptionHandler 500 işleyicisi
        UncategorizedSQLException wrapped = new UncategorizedSQLException("lockDay", SQL, new SQLException("x", "55P03"));
        assertThat(new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class).resolveMethod(wrapped).getName())
                .isEqualTo("handleDataAccess");
    }

    @Test
    @DisplayName("55P03 → CannotAcquireLockException; 40P01 / 40001 → PessimisticLockingFailureException")
    void lockStatesTranslated() {
        assertThat(translator().translate("lockDay", SQL, new SQLException("lock timeout", "55P03")))
                .isInstanceOf(CannotAcquireLockException.class)
                .hasMessageContaining("lockDay").hasMessageContaining("FOR UPDATE");
        assertThat(translator().translate("t", SQL, new SQLException("deadlock detected", "40P01")))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(translator().translate("t", SQL, new SQLException("could not serialize", "40001")))
                .isInstanceOf(PessimisticLockingFailureException.class);
        // toplu ifade: durum bir sonraki istisnada
        BatchUpdateException batch = new BatchUpdateException("batch", (String) null, new int[0]);
        batch.setNextException(new SQLException("lock timeout", "55P03"));
        assertThat(translator().translate("t", SQL, batch)).isInstanceOf(CannotAcquireLockException.class);
    }

    @Test
    @DisplayName("diğer hatalar asıl çeviriciye kalır (benzersizlik ihlali, durumsuz hata, döngülü zincir sınırlı)")
    void othersDelegated() {
        assertThat(translator().translate("t", SQL, new SQLException("duplicate key", "23505")))
                .isInstanceOf(DuplicateKeyException.class);
        DataAccessException none = translator().translate("t", SQL, new SQLException("no state"));
        assertThat(none == null || !(none instanceof PessimisticLockingFailureException)).isTrue();
        assertThat(new OnCallRoutineLockTranslator(null).translate("t", SQL, new SQLException("x", "23505"))).isNull();
        SQLException loop = new SQLException("loop");
        loop.setNextException(loop);
        assertThat(OnCallRoutineLockTranslator.sqlState(loop)).isNull();
    }

    @Test
    @DisplayName("çevrilen 55P03 GlobalExceptionHandler'da 503 LOCK_CONFLICT + Retry-After olur")
    @SuppressWarnings("unchecked")
    void translated55P03Is503() {
        DataAccessException d = translator().translate("lockDay", SQL, new SQLException("lock timeout", "55P03"));
        ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);
        assertThat(resolver.resolveMethod(d).getName()).isEqualTo("handlePessimisticLock");
        GlobalExceptionHandler h = new GlobalExceptionHandler(Mockito.mock(org.springframework.beans.factory.ObjectProvider.class));
        ResponseEntity<Map<String, Object>> r = h.handlePessimisticLock(d);
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).containsEntry("code", "LOCK_CONFLICT");
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("2");
    }

    @Test
    @DisplayName("şablon: kopya kendi sınırını ve çeviricisini taşır; paylaşılan şablona dokunulmaz; veri kaynaksız şablon aynen döner")
    void templateCopy() {
        JdbcTemplate shared = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:lockTranslatorTest"));
        JdbcTemplate t = OnCallRoutineLockTranslator.template(shared, 15);
        assertThat(t).isNotSameAs(shared);
        assertThat(t.getQueryTimeout()).isEqualTo(15);
        assertThat(t.getExceptionTranslator()).isInstanceOf(OnCallRoutineLockTranslator.class);
        assertThat(shared.getExceptionTranslator()).isNotInstanceOf(OnCallRoutineLockTranslator.class);
        JdbcTemplate noDs = new JdbcTemplate();
        assertThat(OnCallRoutineLockTranslator.template(noDs, 15)).isSameAs(noDs);
    }
}
