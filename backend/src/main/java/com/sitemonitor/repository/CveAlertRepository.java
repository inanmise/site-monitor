package com.sitemonitor.repository;

import com.sitemonitor.model.CveAlert;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface CveAlertRepository extends JpaRepository<CveAlert, Long> {
    Optional<CveAlert> findByCveIdAndProductId(String cveId, Long productId);
    List<CveAlert> findTop500ByOrderByDetectedAtDescIdDesc();
    List<CveAlert> findTop50ByEmailStatusInAndEmailAttemptsLessThanOrderByIdAsc(List<String> statuses, int attempts);
    List<CveAlert> findByEmailStatus(String status);

    @Transactional
    void deleteByProductId(Long productId);
}
