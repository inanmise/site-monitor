package com.sitemonitor.repository;

import com.sitemonitor.model.HeartbeatMonitor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Nabız izlemeleri (12. tür, 2026-11-26). Canlı durum ve anahtar kolonları varlıkta {@code updatable = false}: yazımlar
 * YALNIZ buradaki hedefli koşullu UPDATE'lerle (yerel SQL) — bayat okunan bir varlığın kaydı sinyal durumunu ya da döndürülmüş
 * anahtarı geri yazamaz. Genel ping yolundaki deyimler {@value #PING_QUERY_TIMEOUT_MS} ms ile kesilir.
 */
public interface HeartbeatMonitorRepository extends JpaRepository<HeartbeatMonitor, Long> {

    /** Genel ping yolunun deyim zaman aşımı (ms) — kilit beklemesi istek iş parçacığını tutmasın. */
    String PING_QUERY_TIMEOUT_MS = "5000";

    /**
     * Süpürme (lider) okumalarının deyim zaman aşımı (ms) — kaçırılan dönem tekillik okuması, çapa yeniden okuması ve
     * alım sessizliği korumasının "son sinyal" okuması süpürme iş parçacığını sınırsız tutmasın (2026-12-24 prod kapısı).
     */
    String SWEEP_QUERY_TIMEOUT_MS = "10000";

    /** Takım başına AKTİF izleme sayısı (takım sayaçları): {@code [Long teamId, Long count]}. */
    @Query("SELECT m.teamId, COUNT(m) FROM HeartbeatMonitor m WHERE m.active = true AND m.teamId IS NOT NULL GROUP BY m.teamId")
    List<Object[]> countActiveByTeam();

    List<HeartbeatMonitor> findByActiveTrue();

    /** Öksüz alarm temizliğinin kimlik kümesi: TÜM izlemelerin adları (aktif + pasif; alarm anahtarı = ad). */
    @Query("SELECT DISTINCT m.name FROM HeartbeatMonitor m WHERE m.name IS NOT NULL")
    List<String> findOrphanCheckKeys();

    long countByActiveTrue();
    long countByTeamIdAndActiveTrue(Long teamId);
    List<HeartbeatMonitor> findAllByOrderByNameAsc();
    List<HeartbeatMonitor> findByTeamId(Long teamId);
    /** Rehber ve Notlar hedef yetkisi (MonitorTargetTeams) — hedef = izleme adı. */
    List<HeartbeatMonitor> findByName(String name);
    Optional<HeartbeatMonitor> findFirstByNameOrderByIdAsc(String name);

    /** Genel ping yolu: tek dizinli okuma ({@code ux_hbm_public_id}). */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = PING_QUERY_TIMEOUT_MS))
    Optional<HeartbeatMonitor> findByPublicId(String publicId);

    boolean existsByPublicId(String publicId);

    /**
     * Aynı ad (büyük-küçük harf duyarsız, kırpılmış) ile (kendisi hariç) başka izleme var mı — TÜM takımlarda (ad alarm
     * anahtarıdır). PostgreSQL'de yarışı {@code ux_hbm_name_lower} keser ({@code HeartbeatMonitorSchemaPatch}).
     */
    @Query("SELECT COUNT(m) > 0 FROM HeartbeatMonitor m WHERE LOWER(TRIM(m.name)) = LOWER(TRIM(:name)) AND "
         + "(:excludeId IS NULL OR m.id <> :excludeId)")
    boolean existsDuplicateName(@Param("name") String name, @Param("excludeId") Long excludeId);

    /** [teamId, grup adı, sayı] — takım bazlı grup listesi (boş / null hariç). */
    @Query("SELECT m.teamId, m.groupName, COUNT(m) FROM HeartbeatMonitor m "
         + "WHERE m.groupName IS NOT NULL AND m.groupName <> '' GROUP BY m.teamId, m.groupName")
    List<Object[]> groupCountsByTeam();

    /** Bir TAKIMIN grup adını yeniden adlandır. Çağıranda @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE HeartbeatMonitor m SET m.groupName = :newName WHERE LOWER(m.groupName) = LOWER(:oldName) "
         + "AND ((:teamId IS NULL AND m.teamId IS NULL) OR m.teamId = :teamId)")
    int renameGroupForTeam(@Param("teamId") Long teamId, @Param("oldName") String oldName, @Param("newName") String newName);

    /** Bildirim grubu kullanım sorgusu (silme / taşıma ekranı). */
    List<HeartbeatMonitor> findByNotificationGroupId(Long notificationGroupId);

    /** Bildirim grubu → referans sayısı. */
    @Query("SELECT m.notificationGroupId, COUNT(m) FROM HeartbeatMonitor m WHERE m.notificationGroupId IS NOT NULL GROUP BY m.notificationGroupId")
    List<Object[]> countByNotificationGroup();

    // ── Genel ping yolu: canlı durum (koşullu, yalnız İLERİ) ─────────────────

    /**
     * SUCCESS sinyali: yalnız daha YENİ bir son sinyal yoksa ({@code last_terminal_ms < :t}). Eski (sıra dışı) sinyal 0 satır
     * — yalnız geçmişe girer. {@code due_ms} yeni çapadan hesaplanmış beklenti (yalnız arayüz önbelleği).
     */
    @Transactional
    @Modifying
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = PING_QUERY_TIMEOUT_MS))
    @Query(value = "UPDATE heartbeat_monitors SET last_terminal_ms = :t, last_success_ms = :t, last_success_late = :late, "
         + "last_signal = CASE WHEN last_ping_ms IS NULL OR last_ping_ms <= :t THEN 'SUCCESS' ELSE last_signal END, "
         + "last_ping_ms = CASE WHEN last_ping_ms IS NULL OR last_ping_ms < :t THEN :t ELSE last_ping_ms END, "
         + "last_run_id = :runId, last_run_ms = :runMs, last_exit_code = :exitCode, last_message = :message, "
         + "last_source_ip = :ip, due_ms = :due "
         + "WHERE id = :id AND (last_terminal_ms IS NULL OR last_terminal_ms < :t)", nativeQuery = true)
    int recordSuccess(@Param("id") Long id, @Param("t") long t, @Param("late") boolean late, @Param("runId") String runId,
                      @Param("runMs") Long runMs, @Param("exitCode") Integer exitCode, @Param("message") String message,
                      @Param("ip") String ip, @Param("due") Long due);

    /** FAIL sinyali (çapayı da ilerletir — başarısız bir çalışma aynı dönem için ayrıca LATE üretmez). */
    @Transactional
    @Modifying
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = PING_QUERY_TIMEOUT_MS))
    @Query(value = "UPDATE heartbeat_monitors SET last_terminal_ms = :t, last_fail_ms = :t, "
         + "last_signal = CASE WHEN last_ping_ms IS NULL OR last_ping_ms <= :t THEN 'FAIL' ELSE last_signal END, "
         + "last_ping_ms = CASE WHEN last_ping_ms IS NULL OR last_ping_ms < :t THEN :t ELSE last_ping_ms END, "
         + "last_run_id = :runId, last_run_ms = :runMs, last_exit_code = :exitCode, last_message = :message, "
         + "last_source_ip = :ip, due_ms = :due "
         + "WHERE id = :id AND (last_terminal_ms IS NULL OR last_terminal_ms < :t)", nativeQuery = true)
    int recordFail(@Param("id") Long id, @Param("t") long t, @Param("runId") String runId, @Param("runMs") Long runMs,
                   @Param("exitCode") Integer exitCode, @Param("message") String message, @Param("ip") String ip,
                   @Param("due") Long due);

    /** START sinyali: yalnız daha yeni bir başlangıç yoksa. */
    @Transactional
    @Modifying
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = PING_QUERY_TIMEOUT_MS))
    @Query(value = "UPDATE heartbeat_monitors SET last_start_ms = :t, last_run_id = :runId, last_source_ip = :ip, "
         + "last_signal = CASE WHEN last_ping_ms IS NULL OR last_ping_ms <= :t THEN 'START' ELSE last_signal END, "
         + "last_ping_ms = CASE WHEN last_ping_ms IS NULL OR last_ping_ms < :t THEN :t ELSE last_ping_ms END "
         + "WHERE id = :id AND (last_start_ms IS NULL OR last_start_ms < :t)", nativeQuery = true)
    int recordStart(@Param("id") Long id, @Param("t") long t, @Param("runId") String runId, @Param("ip") String ip);

    // ── Süpürme / yaşam döngüsü ──────────────────────────────────────────────

    /**
     * Süpürmenin "sonraki beklenen" önbelleği — okunan çapa (son sonuç + kurulma anı) değişmediyse (araya giren sinyal
     * yeni çapayla zaten yazdı). {@code -1} = çapa yok (hiç sonuç gelmedi).
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET due_ms = :due WHERE id = :id AND COALESCE(last_terminal_ms, -1) = :term "
         + "AND armed_ms = :armed", nativeQuery = true)
    int updateDueIfAnchor(@Param("id") Long id, @Param("due") Long due, @Param("term") long lastTerminal,
                          @Param("armed") long armed);

    /** Önbelleği sil (zamanlama / tatil değişti) — süpürme yeni tanımdan yeniden yazar. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET due_ms = NULL WHERE id = :id", nativeQuery = true)
    int clearDue(@Param("id") Long id);

    /** Devam ettirildi (ya da oluşturuldu): bekleme ŞİMDİDEN başlar — duraklatılmış süre gecikme sayılmaz. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET armed_ms = :armed, due_ms = NULL WHERE id = :id", nativeQuery = true)
    int rearm(@Param("id") Long id, @Param("armed") long armed);

    // ── Anahtar (koşullu — eşzamanlı döndürme 409) ───────────────────────────

    /**
     * Var olan anahtarı döndür (CAS: anahtar okunduğundan beri değişmediyse). {@code enc} = yeni anahtarın SecretCipher kopyası
     * (null = görüntülenemez); özetle AYNI deyimde yazılır — eski anahtarın kopyası asla yeni özetin yanında kalmaz.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET key_hash = :hash, key_enc = :enc, key_hint = :hint, key_created_at = :at, "
         + "key_created_by_name = :by, prev_key_hash = :prevHash, prev_key_expires_ms = :prevExpires "
         + "WHERE id = :id AND key_hash = :old", nativeQuery = true)
    int rotateKeyIfHash(@Param("id") Long id, @Param("old") String oldHash, @Param("hash") String hash,
                        @Param("enc") String keyEnc, @Param("hint") String hint, @Param("at") String createdAt,
                        @Param("by") String createdBy, @Param("prevHash") String prevHash,
                        @Param("prevExpires") Long prevExpiresMs);

    /**
     * İlk anahtar (CAS: hâlâ anahtarsız). PostgreSQL türsüz {@code :old IS NULL}'u tiplendiremediği için ayrı deyim. Aynı
     * UPDATE izlemeyi YENİDEN KURAR ({@code armed_ms = :armed}, {@code due_ms = NULL}): anahtarsız izleme sinyal alamaz, çapası
     * oluşturma anında kalmıştı — günler sonra üretilen ilk anahtar o eski çapadan sahte bir LATE + kaçırılan dönem açıyordu
     * (inceleme 2026-12-03). Beklenti anahtar anından başlar.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET key_hash = :hash, key_enc = :enc, key_hint = :hint, key_created_at = :at, "
         + "key_created_by_name = :by, prev_key_hash = NULL, prev_key_expires_ms = NULL, armed_ms = :armed, due_ms = NULL "
         + "WHERE id = :id AND key_hash IS NULL", nativeQuery = true)
    int setFirstKey(@Param("id") Long id, @Param("hash") String hash, @Param("enc") String keyEnc, @Param("hint") String hint,
                    @Param("at") String createdAt, @Param("by") String createdBy, @Param("armed") long armedMs);

    /**
     * Çapanın yeniden okunması — {@code [lastTerminalMs, armedMs]} (tek satır ya da boş). Süpürme kaçırılan dönem satırlarını
     * yazmadan önce bakar: turun okuduğu çapa arada değiştiyse (sinyal geldi / yeniden kuruldu) satır yazılmaz, sonraki tur
     * yeniden karar verir.
     */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = SWEEP_QUERY_TIMEOUT_MS))
    @Query("SELECT m.lastTerminalMs, m.armedMs FROM HeartbeatMonitor m WHERE m.id = :id")
    List<Object[]> anchorOf(@Param("id") Long id);

    /** Örtüşmeyi şimdi bitir: önceki anahtar artık geçmez. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_monitors SET prev_key_hash = NULL, prev_key_expires_ms = NULL "
         + "WHERE id = :id AND prev_key_hash IS NOT NULL", nativeQuery = true)
    int revokePreviousKey(@Param("id") Long id);
}
