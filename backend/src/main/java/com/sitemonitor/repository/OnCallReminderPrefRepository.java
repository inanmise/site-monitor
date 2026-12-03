package com.sitemonitor.repository;

import com.sitemonitor.model.OnCallReminderPref;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OnCallReminderPrefRepository extends JpaRepository<OnCallReminderPref, Long> {

    /** Zamanlanmış turun ucuz kapısı: kimse açmadıysa kilit / hesap yok. */
    boolean existsByEnabledTrue();

    /** Açık tercihler (sınırlı sayfa — tur başına tavan). */
    List<OnCallReminderPref> findByEnabledTrueOrderByUserIdAsc(Pageable page);
}
