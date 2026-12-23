package com.sitemonitor.repository;

import com.sitemonitor.model.Reminder;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReminderRepository extends JpaRepository<Reminder, Long> {

    /**
     * Liste sırası (sınıra takılınca KESİLEN taraf en az önemli olsun): önce etkinler, bitiş günü erken olan önce (tarihsiz
     * en sonda), sonra en yeni kimlik. {@code ReminderService.LIST_ORDER} aynı kuralı birleşik listede uygular.
     */
    String LIST_ORDER = " ORDER BY CASE WHEN r.status = 'ACTIVE' THEN 0 ELSE 1 END ASC, "
            + "CASE WHEN r.dueDate IS NULL THEN 1 ELSE 0 END ASC, r.dueDate ASC, r.id DESC";

    @Query("SELECT r FROM Reminder r WHERE r.ownerType = 'USER' AND r.ownerUserId = :userId" + LIST_ORDER)
    List<Reminder> findPersonal(@Param("userId") Long userId, Pageable page);

    @Query("SELECT r FROM Reminder r WHERE r.ownerType = 'TEAM' AND r.teamId IN :teamIds" + LIST_ORDER)
    List<Reminder> findForTeams(@Param("teamIds") Collection<Long> teamIds, Pageable page);

    /** Tüm takım hatırlatmaları — yalnız kurum geneli görüntüleyici. */
    @Query("SELECT r FROM Reminder r WHERE r.ownerType = 'TEAM'" + LIST_ORDER)
    List<Reminder> findAllTeamOwned(Pageable page);

    @Query("SELECT COUNT(r) FROM Reminder r WHERE r.ownerType = 'TEAM' AND r.teamId = :teamId")
    long countForTeam(@Param("teamId") Long teamId);

    @Query("SELECT COUNT(r) FROM Reminder r WHERE r.ownerType = 'USER' AND r.ownerUserId = :userId")
    long countPersonal(@Param("userId") Long userId);

    /** Bildirim işinin ucuz kapısı. */
    boolean existsByStatus(String status);

    /**
     * Bildirim turunun adayları — dar satır, kimlik sırasıyla anahtar kümesi sayfası. Satır: {@code [Long id, String ownerType,
     * Long teamId, Long ownerUserId, String dueDate, String dueTime, String leadDays, String scheduledAt, String notifiedMain,
     * String notifiedEsc, String notifiedVal, String validConfirmedAt, String createdAt, String repeatUnit]}.
     */
    @Query("SELECT r.id, r.ownerType, r.teamId, r.ownerUserId, r.dueDate, r.dueTime, r.leadDays, r.scheduledAt, "
            + "r.notifiedMain, r.notifiedEsc, r.notifiedVal, r.validConfirmedAt, r.createdAt, r.repeatUnit "
            + "FROM Reminder r WHERE r.status = 'ACTIVE' AND r.id > :after ORDER BY r.id ASC")
    List<Object[]> findActiveRows(@Param("after") long after, Pageable page);

    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.notifiedMain = :ref WHERE r.id = :id")
    int markMain(@Param("id") Long id, @Param("ref") String ref);

    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.notifiedEsc = :ref WHERE r.id = :id")
    int markEsc(@Param("id") Long id, @Param("ref") String ref);

    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.notifiedVal = :ref WHERE r.id = :id")
    int markVal(@Param("id") Long id, @Param("ref") String ref);

    /**
     * Gelen kutusu: kişiye düşen, 7 gün içinde biten ya da geciken etkin hatırlatmalar — kişisel (sahibi) ya da takım
     * (kişinin üyesi olduğu takımda sorumlusu kişi ya da sorumlusuz). {@code teamIds} boş olamaz (çağıran {@code -1} verir).
     */
    @Query("SELECT r FROM Reminder r WHERE r.status = 'ACTIVE' AND r.dueDate IS NOT NULL AND r.dueDate <= :to AND ("
            + "(r.ownerType = 'USER' AND r.ownerUserId = :uid) OR (r.ownerType = 'TEAM' AND r.teamId IN :teamIds "
            + "AND (r.responsibleUserId = :uid OR r.responsibleUserId IS NULL))) ORDER BY r.dueDate ASC, r.id ASC")
    List<Reminder> findDueForPerson(@Param("uid") Long uid, @Param("teamIds") Collection<Long> teamIds,
                                    @Param("to") String to, Pageable page);

    // ── Yaşam döngüsü (toplu JPQL — varlık yüklenmez) ────────────────────────────────────────────

    @Query("SELECT r.id FROM Reminder r WHERE r.ownerType = 'TEAM' AND r.teamId = :teamId")
    List<Long> idsOfTeam(@Param("teamId") Long teamId);

    @Query("SELECT r.id FROM Reminder r WHERE r.ownerType = 'USER' AND r.ownerUserId = :userId")
    List<Long> idsOfPersonal(@Param("userId") Long userId);

    @Modifying
    @Transactional
    @Query("DELETE FROM Reminder r WHERE r.id IN :ids")
    int deleteByIds(@Param("ids") Collection<Long> ids);

    /** Takım taşıma: takımın hatırlatmaları hedef takıma geçer (sürüm artar — açık düzenleme formu 409 alır). */
    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.teamId = :to, r.version = r.version + 1 WHERE r.ownerType = 'TEAM' AND r.teamId = :from")
    int moveTeam(@Param("from") Long from, @Param("to") Long to);

    /** Kullanıcı silinince sorumlu olduğu takım hatırlatmalarında sorumlu boşalır (bildirim takıma gider). */
    /** Takım taşımada: verilen hatırlatmalardaki sorumlu kişileri (sırasız, sınırlı) — hedef takımda üyelik denetimi için. */
    @Query("SELECT DISTINCT r.responsibleUserId FROM Reminder r WHERE r.id IN :ids AND r.responsibleUserId IS NOT NULL")
    List<Long> responsiblesOf(@Param("ids") Collection<Long> ids);

    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.responsibleUserId = NULL, r.version = r.version + 1 WHERE r.id IN :ids AND r.responsibleUserId = :userId")
    int clearResponsibleIn(@Param("ids") Collection<Long> ids, @Param("userId") Long userId);

    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.responsibleUserId = NULL, r.version = r.version + 1 WHERE r.responsibleUserId = :userId")
    int clearResponsible(@Param("userId") Long userId);

    /** Liste silinince hatırlatmaları "Listesiz"e düşer. */
    @Modifying
    @Transactional
    @Query("UPDATE Reminder r SET r.listId = NULL, r.version = r.version + 1 WHERE r.listId = :listId")
    int clearList(@Param("listId") Long listId);

    /** Liste başına etkin hatırlatma sayısı: {@code [Long listId, Long count]}. */
    @Query("SELECT r.listId, COUNT(r) FROM Reminder r WHERE r.status = 'ACTIVE' AND r.listId IN :ids GROUP BY r.listId")
    List<Object[]> countActiveByList(@Param("ids") Collection<Long> ids);
}
