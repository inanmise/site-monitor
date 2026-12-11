package com.sitemonitor.repository;

import com.sitemonitor.model.NotificationLog;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface NotificationLogRepository extends JpaRepository<NotificationLog, Long> {
    List<NotificationLog> findByAlertEventIdOrderBySentAtDesc(Long alertEventId);

    /**
     * Sonucu gelmeyecek 421 kuyruk satırını kapatır (2026-10-21, çok pod R1 / MP-06) — YALNIZ hâlâ {@code QUEUED_RETRY…}
     * ise (geç gelen gerçek sonuç ya da başka pod önce yazdıysa 0). Kanal teknik hata raporu kuyruk uzlaştırması kullanır.
     */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE NotificationLog n SET n.emailStatus = :status WHERE n.id = :id AND n.emailStatus LIKE 'QUEUED_RETRY%'")
    int failQueuedRetryIfStill(@Param("id") Long id, @Param("status") String status);

    /**
     * 421 yeniden denemesi canlılık damgası (2026-10-22, çok pod R1 inceleme N4) — yalnız hâlâ {@code QUEUED_RETRY…} olan satıra.
     * {@code EmailNotificationService.heartbeatPendingRetries} yazar, {@code MailRetryOrphanSweeper} okur.
     */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query(value = "UPDATE notification_logs SET retry_alive_at = :at WHERE id = :id AND email_status LIKE 'QUEUED_RETRY%'",
            nativeQuery = true)
    int touchRetryAlive(@Param("id") Long id, @Param("at") String at);

    /** Alıcı adresi başına EN SON webhook teslimatı (SKIPPED hariç) — eskalasyon listesindeki "son teslimat" sütunu (2026-09-20). */
    @org.springframework.data.jpa.repository.Query("""
            select n from NotificationLog n
            where n.id in (
                select max(n2.id) from NotificationLog n2
                where n2.recipientEmail is not null and n2.webhookStatus is not null and n2.webhookStatus <> 'SKIPPED'
                group by lower(n2.recipientEmail))
            """)
    List<NotificationLog> findLatestWebhookPerRecipient();

    /**
     * Async 421-retry'ın terminal sonucunu (SENT/FAILED) geri-yazmak için: ilk denemede
     * "QUEUED_RETRY..." kaydedilen log satırını subject ile bulur (en güncel). Subject
     * prefiks+seviye+domain+tip içerdiğinden yeterince benzersiz; eşleşme yoksa boş döner.
     */
    Optional<NotificationLog> findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(
            String subject, String emailStatusPrefix);

    /**
     * Aynı konulu en yeni 20 kuyruk satırı (inceleme 2026-10-18): aynı konu birden çok alıcıya AYRI postayla gidiyorsa (ör. her
     * PO'ya onay isteği / hatırlatma) yeniden deneme sonucu alıcısı eşleşen satıra yazılır; eşleşme yoksa eski kural.
     */
    java.util.List<NotificationLog> findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(
            String subject, String emailStatusPrefix);

    /** Trigger'a göre arşiv (en yeni üstte) — haftalık erişilebilirlik giden mail geçmişi için. */
    List<NotificationLog> findByTriggerInOrderBySentAtDesc(Collection<String> triggers, Pageable pageable);

    /**
     * Bu gönderimin izi yazıldı mı (haftalık nöbet bildirimi, 2026-11-15): satır kapanamadan pod durduysa süpürme ikinci
     * bir "sonuç bilinmiyor" izi yazmaz. Konu takım + haftayı taşır.
     */
    boolean existsByTriggerAndSubjectAndSentAtGreaterThanEqual(String trigger, String subject, String sentAt);

    /** Bir tetik + konuyla belirli andan sonra yazılmış son iz (bayat gönderimi izindeki sonuçla kapatmak için). */
    Optional<NotificationLog> findTopByTriggerAndSubjectAndSentAtGreaterThanEqualOrderByIdDesc(String trigger, String subject,
                                                                                         String sentAt);

    /**
     * Nöbet rutini "Kişiye bildir" (2026-12-03): yarıda kalan alıcı satırının izi bu KİŞİYE (adres) yazıldı mı — aynı konulu
     * başka bir alıcının satırı bu kişiyi izlenmiş saymaz.
     */
    boolean existsByTriggerAndSubjectAndRecipientEmailAndSentAtGreaterThanEqual(String trigger, String subject,
                                                                               String recipientEmail, String sentAt);

    /** Aynı kural, konusuz (yanıt özetinin konusu yanıt sayısına göre değişir). */
    boolean existsByTriggerAndRecipientEmailAndSentAtGreaterThanEqual(String trigger, String recipientEmail, String sentAt);

    /**
     * Tek satırın posta durumu (dar okuma — gövde / alıcı listesi okunmaz). Haftalık nöbet bildiriminin kuyruktaki (421)
     * e-postası bu satırın yazılan sonucundan uzlaştırılır (2026-11-17).
     */
    @Query("SELECT n.emailStatus FROM NotificationLog n WHERE n.id = :id")
    Optional<String> findEmailStatusById(@Param("id") Long id);

    /**
     * Bulk count: returns [alertEventId, sentCount, failedCount, webhookSentCount] rows.
     * "SENT" is a single canonical string; "FAILED..." may carry a reason suffix.
     * TAKIM bildirimleri sayılır: 7/24 (NOC) satırları ({@code recipientRole = 'NOC'}) alarm listesindeki
     * {@code email_sent_count}'u ve haftalık raporun bildirim sayısını şişirmesin (2026-09-27).
     * <p>O-A3-6 (2026-09-29): dördüncü kolon KONTAK WEBHOOK'u (Teams/Slack) ile teslim edilen satır sayısı — webhook-tek
     * kurulumda satırın {@code emailStatus}'u "SKIPPED: alıcı yok" olduğundan alarm ekranda "kimseye ulaşmadı" görünüyordu.
     * <p>İ3 §3 (2026-12-03): 202 ile kabul edilen webhook ({@code ACCEPTED…}, Teams Workflows) teslime verilmiş sayılır —
     * 421 kuyruğundaki e-posta gibi; "kimseye ulaşmadı" demez, ekran ayrıca "doğrulanamadı" der.
     * <p>İ1 inceleme L7 (2026-12-03): sahiplenme bildiriminin karar satırları ({@code trigger = 'ACK_NOTICE'}) alarmın teslimi
     * değildir — sayılmaz (havuz görevi almadığında yazılan {@code FAILED:} satırı alarmı "e-posta başarısız" göstermesin).
     * <p>İ2 §11 (2026-12-03): kimseye ulaşmayan alarm ağının lidere / nöbetçiye giden güvenlik bildirimi
     * ({@code trigger = 'UNREACHED_NET'}) de takımın teslimi değildir — alarm "kimseye ulaşmadı" görünmeye devam eder.
     */
    @Query("""
       SELECT n.alertEventId,
              SUM(CASE WHEN n.emailStatus = 'SENT' THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.emailStatus LIKE 'FAILED%' THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.webhookStatus = 'SENT' OR n.webhookStatus LIKE 'ACCEPTED%' THEN 1 ELSE 0 END)
       FROM NotificationLog n
       WHERE n.alertEventId IN :ids AND (n.recipientRole IS NULL OR n.recipientRole <> 'NOC')
         AND (n.trigger IS NULL OR n.trigger NOT IN ('ACK_NOTICE', 'UNREACHED_NET'))
       GROUP BY n.alertEventId
    """)
    List<Object[]> countByAlertIds(@Param("ids") Collection<Long> ids);

    /**
     * Zamana bağlı eskalasyon adımının SAAT ÇAPASI (2026-10-01): alarm başına verilen tetiklerdeki (INITIAL / ESCALATION)
     * EN SON satır anı — [alertEventId, max(sentAt)]. Seviye artışı yeni çapadır (onay da o anda düşer); bakımda ertelenmiş
     * ilk bildirim gerçekten gittiği andan sayılır. Aday alarmların hepsi için TEK sorgu (idx_nl_alert_event_id).
     */
    @Query("""
       SELECT n.alertEventId, MAX(n.sentAt)
       FROM NotificationLog n
       WHERE n.alertEventId IN :ids AND n.trigger IN :triggers
       GROUP BY n.alertEventId
    """)
    List<Object[]> latestSentAtByAlertIds(@Param("ids") Collection<Long> ids,
                                          @Param("triggers") Collection<String> triggers);

    @Query("SELECT COUNT(n) FROM NotificationLog n WHERE (n.emailStatus = 'SENT' OR n.emailStatus LIKE 'FAILED%') AND n.sentAt >= :cutoff")
    long countAttemptedSince(@Param("cutoff") String cutoff);

    @Query("SELECT COUNT(n) FROM NotificationLog n WHERE n.emailStatus = 'SENT' AND n.sentAt >= :cutoff")
    long countSentSince(@Param("cutoff") String cutoff);

    @Query("SELECT COUNT(n) FROM NotificationLog n WHERE n.sentAt >= :cutoff")
    long countAllSince(@Param("cutoff") String cutoff);

    /**
     * Sistem Sağlığı SMTP kutusunun dört dönemi (1 / 7 / 15 / 30 gün) TEK geçişte (performans 2026-11-06, PF2 #10): eskiden
     * dönem başına {@link #countAttemptedSince} + {@link #countSentSince} + {@link #countAllSince} = 12 ayrı tarama. Tek satır,
     * dönem başına üç sütun (denenen = SENT + FAILED*, gönderilen = SENT, toplam), sıra c1, c2, c3, c4; {@code c4} en eski kesim
     * olmalı (WHERE onunla). Satır yoksa SUM null döner — okuyan 0 sayar.
     */
    @Query("""
            SELECT
              SUM(CASE WHEN n.sentAt >= :c1 AND (n.emailStatus = 'SENT' OR n.emailStatus LIKE 'FAILED%') THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c1 AND n.emailStatus = 'SENT' THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c1 THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c2 AND (n.emailStatus = 'SENT' OR n.emailStatus LIKE 'FAILED%') THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c2 AND n.emailStatus = 'SENT' THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c2 THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c3 AND (n.emailStatus = 'SENT' OR n.emailStatus LIKE 'FAILED%') THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c3 AND n.emailStatus = 'SENT' THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.sentAt >= :c3 THEN 1 ELSE 0 END),
              SUM(CASE WHEN (n.emailStatus = 'SENT' OR n.emailStatus LIKE 'FAILED%') THEN 1 ELSE 0 END),
              SUM(CASE WHEN n.emailStatus = 'SENT' THEN 1 ELSE 0 END),
              COUNT(n)
            FROM NotificationLog n WHERE n.sentAt >= :c4
            """)
    List<Object[]> smtpPeriodCounts(@Param("c1") String c1, @Param("c2") String c2,
                                    @Param("c3") String c3, @Param("c4") String c4);

    @Query("SELECT n FROM NotificationLog n WHERE n.emailStatus LIKE 'FAILED%' AND n.sentAt >= :cutoff ORDER BY n.sentAt DESC")
    List<NotificationLog> findFailedSince(@Param("cutoff") String cutoff);

    @Query("SELECT n FROM NotificationLog n WHERE n.emailStatus <> 'SENT' AND n.sentAt >= :cutoff ORDER BY n.sentAt DESC")
    List<NotificationLog> findNonSentSince(@Param("cutoff") String cutoff);

    @Query("SELECT n FROM NotificationLog n WHERE n.sentAt >= :cutoff ORDER BY n.sentAt DESC")
    List<NotificationLog> findAllSince(@Param("cutoff") String cutoff);

    /**
     * {@link #findAllSince}'in GÖVDESİZ hâli (performans 2026-11-06, PF2 #6): {@code message} (tam HTML posta gövdesi, satır
     * başına onlarca KB — yerel 7 günde 140 satır ≈ 3 M karakter) okunmaz; "Bugün" panelinin teslim edilemeyen bildirim kartı
     * ve tekrarlayan posta hatası alanları yalnız durum alanlarını kullanır. Sıra: alertEventId, sentAt, recipientEmail,
     * subject, emailStatus, webhookStatus. Sıralama {@link #findAllSince} ile aynı (+ eşitlikte id).
     */
    @Query("SELECT n.alertEventId, n.sentAt, n.recipientEmail, n.subject, n.emailStatus, n.webhookStatus "
         + "FROM NotificationLog n WHERE n.sentAt >= :cutoff ORDER BY n.sentAt DESC, n.id DESC")
    List<Object[]> findStatusRowsSince(@Param("cutoff") String cutoff);

    /**
     * SMTP Gönderim Logu penceresi (2026-09-19; SmtpLogQueryService) — {@code message} (tam HTML gövde, satır
     * başına onlarca KB) HARİÇ sütunlar. Tam varlık listesi 30 günlük pencerede yüz MB'a çıkıyordu; gövde
     * yalnız satır detayında ({@code findById}) okunur. Sıra: id, alertEventId, sentAt, recipientName,
     * recipientEmail, recipientRole, subject, emailStatus, webhookStatus, trigger, emailFrom, cc.
     */
    @Query("""
            SELECT n.id, n.alertEventId, n.sentAt, n.recipientName, n.recipientEmail, n.recipientRole, n.subject,
                   n.emailStatus, n.webhookStatus, n.trigger, n.emailFrom, n.cc
            FROM NotificationLog n
            WHERE n.sentAt >= :from AND n.sentAt <= :to
            ORDER BY n.sentAt DESC, n.id DESC
            """)
    List<Object[]> findWindowRows(@Param("from") String from, @Param("to") String to);

    /** Aynı alarmın tüm gönderimleri (satır detayındaki "zincir") — gövdesiz. */
    @Query("""
            SELECT n.id, n.alertEventId, n.sentAt, n.recipientName, n.recipientEmail, n.recipientRole, n.subject,
                   n.emailStatus, n.webhookStatus, n.trigger, n.emailFrom, n.cc
            FROM NotificationLog n WHERE n.alertEventId = :alertEventId ORDER BY n.sentAt DESC, n.id DESC
            """)
    List<Object[]> findChainRows(@Param("alertEventId") Long alertEventId);

    /**
     * Kanal teknik hata raporu gönderim günlüğü (2026-10-18, R18 / E22): kanalın bağlı satırları ({@code techErrorChannelId}),
     * verilen tetikleyicilerle, durum sınıfı süzgeciyle (all | sent | queued | skipped | failed —
     * {@code TechErrorReportSender.classify} ile aynı kural), en yeni önce. Gövdesiz. Sıra: id, sentAt, trigger,
     * recipientRole, emailStatus, recipientEmail, cc, techErrorReportId. Kısmi indeks {@code idx_nl_te_channel}
     * ({@code (tech_error_channel_id, id) WHERE tech_error_channel_id IS NOT NULL}, {@code DeferredIndexBuilder.CATALOG}) kanal
     * eşitliğini ve {@code ORDER BY id DESC}'i (geriye tarama) birlikte karşılar; teknik hata satırları tablonun küçük bir parçası.
     */
    @Query("""
            SELECT n.id, n.sentAt, n.trigger, n.recipientRole, n.emailStatus, n.recipientEmail, n.cc, n.techErrorReportId
            FROM NotificationLog n
            WHERE n.techErrorChannelId = :channelId AND n.trigger IN :triggers
              AND (:cls = 'all'
                OR (:cls = 'sent' AND n.emailStatus = 'SENT')
                OR (:cls = 'queued' AND n.emailStatus LIKE 'QUEUED_RETRY%')
                OR (:cls = 'skipped' AND n.emailStatus LIKE 'SKIPPED%')
                OR (:cls = 'failed' AND (n.emailStatus IS NULL OR (n.emailStatus <> 'SENT'
                    AND n.emailStatus NOT LIKE 'QUEUED_RETRY%' AND n.emailStatus NOT LIKE 'SKIPPED%'))))
            ORDER BY n.id DESC
            """)
    List<Object[]> findTechErrorSendLog(@Param("channelId") Long channelId, @Param("triggers") Collection<String> triggers,
                                        @Param("cls") String cls, Pageable pageable);

    /** {@link #findTechErrorSendLog} ile aynı süzgecin toplamı (sayfalama). */
    @Query("""
            SELECT COUNT(n) FROM NotificationLog n
            WHERE n.techErrorChannelId = :channelId AND n.trigger IN :triggers
              AND (:cls = 'all'
                OR (:cls = 'sent' AND n.emailStatus = 'SENT')
                OR (:cls = 'queued' AND n.emailStatus LIKE 'QUEUED_RETRY%')
                OR (:cls = 'skipped' AND n.emailStatus LIKE 'SKIPPED%')
                OR (:cls = 'failed' AND (n.emailStatus IS NULL OR (n.emailStatus <> 'SENT'
                    AND n.emailStatus NOT LIKE 'QUEUED_RETRY%' AND n.emailStatus NOT LIKE 'SKIPPED%'))))
            """)
    long countTechErrorSendLog(@Param("channelId") Long channelId, @Param("triggers") Collection<String> triggers,
                               @Param("cls") String cls);

    /**
     * Kimseye ulaşmayan alarm ağı (İ2 §11): alarm başına teslim kararı için dar okuma — [alertEventId, emailStatus,
     * webhookStatus, trigger]. Gövde / alıcı listesi okunmaz.
     */
    @Query("SELECT n.alertEventId, n.emailStatus, n.webhookStatus, n.trigger FROM NotificationLog n WHERE n.alertEventId IN :ids")
    List<Object[]> findDeliveryRowsByAlertIds(@Param("ids") Collection<Long> ids);

    /** Karar satırı tekilliği (İ2): bu alarm için bu tetik + durumla satır var mı. */
    boolean existsByAlertEventIdAndTriggerAndEmailStatus(Long alertEventId, String trigger, String emailStatus);

    /** Bu alarm için bu tetikle {@code since} anından sonra yazılmış satır var mı (İ2 §8: onay süresinin dolduğu an). */
    boolean existsByAlertEventIdAndTriggerAndSentAtGreaterThanEqual(Long alertEventId, String trigger, String since);
}
