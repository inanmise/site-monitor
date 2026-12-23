package com.sitemonitor.repository;

import com.sitemonitor.model.ReminderImage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/** Görsel baytı yalnız {@link #findData} ile okunur; diğer okumalar dar projeksiyondur. */
public interface ReminderImageRepository extends JpaRepository<ReminderImage, Long> {

    /** Satır: {@code [Long id, String fileName, String contentType, Long sizeBytes, Integer width, Integer height,
     *  String createdAt, String createdByName]}. */
    @Query("SELECT i.id, i.fileName, i.contentType, i.sizeBytes, i.width, i.height, i.createdAt, i.createdByName "
            + "FROM ReminderImage i WHERE i.reminderId = :id ORDER BY i.id ASC")
    List<Object[]> metaFor(@Param("id") Long id);

    /** Satır: {@code [Long reminderId, String contentType, Long sizeBytes, String createdAt]}; yoksa boş. */
    @Query("SELECT i.reminderId, i.contentType, i.sizeBytes, i.createdAt FROM ReminderImage i WHERE i.id = :id")
    List<Object[]> headOf(@Param("id") Long id);

    @Query("SELECT i.data FROM ReminderImage i WHERE i.id = :id")
    byte[] findData(@Param("id") Long id);

    @Query("SELECT i.reminderId, COUNT(i) FROM ReminderImage i WHERE i.reminderId IN :ids GROUP BY i.reminderId")
    List<Object[]> countsFor(@Param("ids") Collection<Long> ids);

    @Query("SELECT COUNT(i) FROM ReminderImage i WHERE i.reminderId = :id")
    long countFor(@Param("id") Long id);

    @Query("SELECT COALESCE(SUM(i.sizeBytes), 0) FROM ReminderImage i WHERE i.ownerKey = :key")
    long bytesOf(@Param("key") String key);

    /** Tek hatırlatmanın görsellerinin toplam baytı — başka takıma taşırken hedef takımın bayt sınırı için. */
    @Query("SELECT COALESCE(SUM(i.sizeBytes), 0) FROM ReminderImage i WHERE i.reminderId = :id")
    long bytesForReminder(@Param("id") Long id);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderImage i WHERE i.id = :id AND i.reminderId = :reminderId")
    int deleteOne(@Param("id") Long id, @Param("reminderId") Long reminderId);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderImage i WHERE i.reminderId IN :ids")
    int deleteForReminders(@Param("ids") Collection<Long> ids);

    @Modifying
    @Transactional
    @Query("UPDATE ReminderImage i SET i.ownerKey = :to WHERE i.reminderId IN :ids")
    int setOwnerKey(@Param("ids") Collection<Long> ids, @Param("to") String to);
}
