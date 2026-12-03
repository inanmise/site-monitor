package com.sitemonitor.repository;

import com.sitemonitor.model.MaintenanceWindow;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface MaintenanceWindowRepository extends JpaRepository<MaintenanceWindow, Long> {

    List<MaintenanceWindow> findAllByOrderByStartAtDesc();

    /** Etkin (duraklatılmamış) pencereler — cache refresh'i için. */
    List<MaintenanceWindow> findByActiveTrue();

    /** Bitişte doğrulanacak etkin pencereler (İ2 §10) — doğrulama işinin tek sorgusu. */
    List<MaintenanceWindow> findByVerifyAtEndTrueAndActiveTrue();

    /** Bakım sonu doğrulamasının ucuz ön kapısı (İ2 §10; inceleme 2026-12-03, DÜŞÜK-4). */
    boolean existsByVerifyAtEndTrueAndActiveTrue();

    /**
     * Haftalık raporun "Sistemden ekle" bakım pencereleri (2026-11-26, inceleme D9): YALNIZ takımın etkin pencereleri ve
     * takımsız "tüm izlemeler" pencereleri; tavan {@code page}, 5 sn sorgu sınırı.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT w FROM MaintenanceWindow w WHERE w.active = true AND (w.teamId = :team"
            + " OR (w.teamId IS NULL AND w.allMonitors = true)) ORDER BY w.id")
    List<MaintenanceWindow> findActiveForTeamOrOrg(@Param("team") Long team, org.springframework.data.domain.Pageable page);

    /**
     * Duraklat / sürdür (H paketi 2026-11-26): YALNIZ {@code active} + {@code updated_at} — okunan varlığın bütünü
     * kaydedilmez (eşzamanlı düzenleme geri yazılmasın). Durum zaten istenen değerdeyse 0 satır (iz / denetim yok).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE MaintenanceWindow w SET w.active = :active, w.updatedAt = :at "
            + "WHERE w.id = :id AND (w.active IS NULL OR w.active <> :active)")
    int setActiveIfChanged(@Param("id") Long id, @Param("active") boolean active, @Param("at") String at);
}
