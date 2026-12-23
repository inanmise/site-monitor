package com.sitemonitor.service.reminder;

import com.sitemonitor.model.Reminder;
import jakarta.persistence.PersistenceException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hatırlatmalar (2026-12-17 inceleme, bulgu 6): kilit hatası eşlemesi — iyimser kilit / eski durum 409
 * ({@code CONCURRENT_MODIFICATION}), kötümser kilit / bekleme süresi 503 ({@code LOCK_CONFLICT}); Hibernate istisnaları
 * neden zincirinde de bulunur; ilgisiz kalıcılık hatası olduğu gibi döner.
 */
class ReminderLockFailureTest {

    static RuntimeException map(PersistenceException e) {
        return ReminderService.lockFailure(e, Reminder.class, 7L);
    }

    static SQLException sql() {
        return new SQLException("kilit", "55P03");
    }

    @Test
    @DisplayName("jakarta istisnaları: iyimser → 409, kötümser / zaman aşımı → 503")
    void jakartaTypes() {
        assertThat(map(new jakarta.persistence.OptimisticLockException("x")))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(map(new jakarta.persistence.PessimisticLockException("x")))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(map(new jakarta.persistence.LockTimeoutException("x")))
                .isInstanceOf(PessimisticLockingFailureException.class);
    }

    @Test
    @DisplayName("neden zincirindeki Hibernate istisnaları (iki kat sarılı da) eşlenir")
    void hibernateCauses() {
        assertThat(map(new PersistenceException("x",
                new org.hibernate.exception.LockAcquisitionException("kilit", sql(), "select"))))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(map(new PersistenceException("x",
                new org.hibernate.PessimisticLockException("kilit", sql(), "select"))))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(map(new PersistenceException("x", new RuntimeException("sarıcı",
                new org.hibernate.exception.LockTimeoutException("bekleme", sql(), "select")))))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(map(new PersistenceException("x", new org.hibernate.StaleStateException("eski"))))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(map(new PersistenceException("x", new RuntimeException("sarıcı",
                new org.hibernate.StaleStateException("eski")))))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    @DisplayName("ilgisiz kalıcılık hatası aynı nesne olarak döner")
    void unrelatedReturnedAsIs() {
        PersistenceException plain = new PersistenceException("x", new SQLException("başka", "23505"));
        assertThat(map(plain)).isSameAs(plain);
        PersistenceException noCause = new PersistenceException("y");
        assertThat(map(noCause)).isSameAs(noCause);
    }
}
