package com.sitemonitor.repository;

import com.sitemonitor.model.OnCallReminderPref;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OnCallReminderPrefRepository extends JpaRepository<OnCallReminderPref, Long> {

    /** Zamanlanmış turun ucuz kapısı: kimse açmadıysa kilit / hesap yok. */
    boolean existsByEnabledTrue();

    /**
     * Açık tercihler, verilen kullanıcı kimliğinden SONRAKİLER (anahtar kümesi sayfası). Tur başına tavanı aşan kayıtlar
     * pod başına imleçle sonraki turlarda okunur — 1000'den fazla tercihte sondakiler de okunur.
     */
    List<OnCallReminderPref> findByEnabledTrueAndUserIdGreaterThanOrderByUserIdAsc(Long afterUserId, Pageable page);
}
