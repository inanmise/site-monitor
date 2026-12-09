package com.sitemonitor.repository;

import com.sitemonitor.model.AdAccountSyncRun;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/** Gece AD eşitlemesi turları (Y2). Hedefli yazmalar koşulludur — bir turu yalnız sahibi / ilk yakalayan değiştirir. */
public interface AdAccountSyncRunRepository extends JpaRepository<AdAccountSyncRun, Long> {

    List<AdAccountSyncRun> findByOrderByIdDesc(Pageable page);

    List<AdAccountSyncRun> findByStatusInOrderByIdDesc(Collection<String> statuses, Pageable page);

    /** Belirli bir andan önce başlayıp hâlâ RUNNING kalan turlar (koşucu pod öldü). */
    @Query("SELECT r FROM AdAccountSyncRun r WHERE r.status = 'RUNNING' AND r.startedAt < :before ORDER BY r.id")
    List<AdAccountSyncRun> findStaleRunning(@Param("before") String before, Pageable page);

    /** Pasife alınanlar listesi (tur İÇİNDE, yalnız RUNNING iken). */
    @Modifying
    @Transactional
    @Query("UPDATE AdAccountSyncRun r SET r.deactivatedJson = :json, r.deactivatedCount = :count "
            + "WHERE r.id = :id AND r.status = 'RUNNING'")
    int writeDeactivated(@Param("id") long id, @Param("json") String json, @Param("count") int count);

    /** Yarım kalmış turu kapatır — yalnız hâlâ RUNNING ise (iki pod aynı turu iki kez kapatamaz). */
    @Modifying
    @Transactional
    @Query("UPDATE AdAccountSyncRun r SET r.status = 'INTERRUPTED', r.outcome = 'POD_STOPPED', r.finishedAt = :at "
            + "WHERE r.id = :id AND r.status = 'RUNNING'")
    int settleStale(@Param("id") long id, @Param("at") String at);

    /** Bildirim sahiplenmesi: yalnız henüz kimse sahiplenmediyse. */
    @Modifying
    @Transactional
    @Query("UPDATE AdAccountSyncRun r SET r.notifyState = 'SENDING' WHERE r.id = :id AND r.notifyState IS NULL")
    int claimNotify(@Param("id") long id);

    /** Bildirim sonucu — yalnız sahiplenilmiş (SENDING) satırda. */
    @Modifying
    @Transactional
    @Query("UPDATE AdAccountSyncRun r SET r.notifyState = :state WHERE r.id = :id AND r.notifyState = 'SENDING'")
    int finishNotify(@Param("id") long id, @Param("state") String state);

    /** Bildirim gerekmedi (kimse pasife alınmadı) — yalnız NULL iken. */
    @Modifying
    @Transactional
    @Query("UPDATE AdAccountSyncRun r SET r.notifyState = 'NONE' WHERE r.id = :id AND r.notifyState IS NULL")
    int markNotifyNone(@Param("id") long id);

    /** Saklama: en yeni {@code keepFromId} altındakileri siler (kendi kendini budama). */
    @Modifying
    @Transactional
    @Query("DELETE FROM AdAccountSyncRun r WHERE r.id < :keepFromId AND r.status <> 'RUNNING'")
    int deleteOlderThan(@Param("keepFromId") long keepFromId);
}
