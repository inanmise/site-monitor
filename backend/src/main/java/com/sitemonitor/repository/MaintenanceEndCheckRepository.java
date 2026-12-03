package com.sitemonitor.repository;

import com.sitemonitor.model.MaintenanceEndCheck;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * Bakım sonu doğrulaması satırları (İ2 §10) — yalnız OKUMA (liste satırının "son doğrulama" bilgisi). Yazımlar JDBC ile
 * {@code MaintenanceEndVerifier}'da (sahiplenme → bekleme → özet).
 */
public interface MaintenanceEndCheckRepository extends JpaRepository<MaintenanceEndCheck, Long> {

    /** Verilen pencerelerin doğrulama satırları — en yenisi önce (pencere başına ilk satır = son doğrulama). */
    @Query("SELECT c FROM MaintenanceEndCheck c WHERE c.windowId IN :ids ORDER BY c.windowId ASC, c.occurrenceEnd DESC, c.id DESC")
    List<MaintenanceEndCheck> findForWindows(@Param("ids") Collection<Long> ids);
}
