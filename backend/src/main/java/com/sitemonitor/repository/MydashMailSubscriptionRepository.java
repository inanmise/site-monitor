package com.sitemonitor.repository;

import com.sitemonitor.model.MydashMailSubscription;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface MydashMailSubscriptionRepository extends JpaRepository<MydashMailSubscription, Long> {

    /** Zamanlanmış turun ucuz kapısı: kimse açmadıysa kilit / hesap yok. */
    boolean existsByEnabledTrue();

    /** Açık abonelikler, verilen kullanıcı kimliğinden SONRAKİLER (anahtar kümesi sayfası; pod başına imleç). */
    List<MydashMailSubscription> findByEnabledTrueAndUserIdGreaterThanOrderByUserIdAsc(Long afterUserId, Pageable page);

    /** Silinmiş kişinin aboneliği (toplu JPQL; 1 = bu pod kaldırdı, 0 = başka pod / zaten yok). */
    @Modifying
    @Transactional
    @Query("DELETE FROM MydashMailSubscription s WHERE s.userId = :userId")
    int deleteByUser(@Param("userId") Long userId);
}
