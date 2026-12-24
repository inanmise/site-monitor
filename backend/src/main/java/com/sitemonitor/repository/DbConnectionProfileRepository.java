package com.sitemonitor.repository;

import com.sitemonitor.model.DbConnectionProfile;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface DbConnectionProfileRepository extends JpaRepository<DbConnectionProfile, Long> {

    List<DbConnectionProfile> findByTeamIdOrderByNameAsc(Long teamId);
    List<DbConnectionProfile> findByTeamIdInOrderByNameAsc(Collection<Long> teamIds);
    List<DbConnectionProfile> findAllByOrderByNameAsc();
    long countByTeamId(Long teamId);

    @Query("SELECT COUNT(p) > 0 FROM DbConnectionProfile p WHERE LOWER(p.name) = LOWER(:name) AND p.teamId = :teamId "
         + "AND (:excludeId IS NULL OR p.id <> :excludeId)")
    boolean existsDuplicate(@Param("name") String name, @Param("teamId") Long teamId, @Param("excludeId") Long excludeId);

    /** "Bağlantıyı dene" sonucu — yalnız sağlık kolonları; sürüm yalnız bilindiğinde güncellenir. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.lastTestAt = :at, p.lastTestOk = :ok, p.lastTestMs = :ms, "
         + "p.lastTestError = :error, p.serverVersion = COALESCE(:version, p.serverVersion) WHERE p.id = :id")
    int recordTest(@Param("id") Long id, @Param("at") String at, @Param("ok") Boolean ok, @Param("ms") Integer ms,
                   @Param("error") String error, @Param("version") String version);

    /** Son bağlantı denemesinin hesap yetkisi özeti (r177) — yalnız bu kolon. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.lastPrivilegesJson = :json WHERE p.id = :id")
    int recordPrivileges(@Param("id") Long id, @Param("json") String json);

    /** İzleme çalıştırması bağlantıyı kullandı (başarılı). */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.lastUsedAt = :at, p.lastDurationMs = :ms, p.lastOkAt = :at WHERE p.id = :id")
    int recordUseOk(@Param("id") Long id, @Param("at") String at, @Param("ms") Integer ms);

    /**
     * Başarılı kullanım, SEYRELTİLMİŞ (performans 2026-11-17, inceleme): yalnız son başarılı yazım {@code :cutoff}'tan eskiyse,
     * ondan sonra bir hata ya da bağlantı denemesi yazıldıysa (en yeni sinyal başarısızdı — durum hemen "ok"a dönsün) ya da
     * damga ileride (saat kayması) ise yazılır. Kural SQL'de: hangi pod çalıştırırsa çalıştırsın aynı karar (pod belleği yok).
     * Zamanlar aynı biçimli ISO metinler ({@code yyyy-MM-ddTHH:mm:ss}, UTC) — sözlük sırası = zaman sırası.
     */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.lastUsedAt = :at, p.lastDurationMs = :ms, p.lastOkAt = :at WHERE p.id = :id "
         + "AND (p.lastOkAt IS NULL OR p.lastOkAt < :cutoff OR p.lastOkAt > :at "
         + "OR (p.lastErrorAt IS NOT NULL AND p.lastErrorAt >= p.lastOkAt) "
         + "OR (p.lastTestAt IS NOT NULL AND p.lastTestAt >= p.lastOkAt))")
    int recordUseOkIfStale(@Param("id") Long id, @Param("at") String at, @Param("ms") Integer ms, @Param("cutoff") String cutoff);

    /** İzleme çalıştırması bağlantıyı kullandı (hata — maskeli metin). */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.lastUsedAt = :at, p.lastDurationMs = :ms, p.lastErrorAt = :at, "
         + "p.lastError = :error WHERE p.id = :id")
    int recordUseError(@Param("id") Long id, @Param("at") String at, @Param("ms") Integer ms, @Param("error") String error);

    /**
     * Parola değişimi (yeni değer ya da temizleme) — {@code password_enc} varlıkta {@code updatable = false} (inceleme
     * 2026-10-31, D4): düzenleme okunduğu andaki şifreli metni geri yazıp anahtar döndürmenin yeniden şifrelemesini ezmesin.
     */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.passwordEnc = :enc WHERE p.id = :id")
    int updatePasswordEnc(@Param("id") Long id, @Param("enc") String enc);

    // ── V-A güvenli bağlantı: kimlik doğrulama devresi (küme geneli — durum satırda, koşullu UPDATE) ────────────────────

    /** Ardışık DB_AUTH: sayaç + 1 (devre kapalıyken). 1 = yazıldı. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authFailCount = COALESCE(p.authFailCount, 0) + 1 "
         + "WHERE p.id = :id AND p.authBreakerOpenAt IS NULL")
    int noteAuthFail(@Param("id") Long id);

    /** Eşiğe ulaşan sayaç devreyi AÇAR — yalnız bir çağrı 1 döner (denetim satırını o yazar). */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerOpenAt = :at, p.authBreakerProbeAt = NULL "
         + "WHERE p.id = :id AND p.authBreakerOpenAt IS NULL AND COALESCE(p.authFailCount, 0) >= :threshold")
    int openAuthBreaker(@Param("id") Long id, @Param("at") String at, @Param("threshold") int threshold);

    /** Giriş başarılı (devre kapalıyken): ardışık sayaç sıfırlanır — yalnız sayaç > 0 iken yazar. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authFailCount = 0 WHERE p.id = :id AND p.authBreakerOpenAt IS NULL "
         + "AND p.authFailCount IS NOT NULL AND p.authFailCount <> 0")
    int resetAuthFails(@Param("id") Long id);

    /** Devreyi KAPATIR (başarılı bağlantı denemesi / parola değişimi / başarılı yoklama). 1 = bu çağrı kapattı. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerOpenAt = NULL, p.authBreakerProbeAt = NULL, p.authFailCount = 0 "
         + "WHERE p.id = :id AND p.authBreakerOpenAt IS NOT NULL")
    int closeAuthBreaker(@Param("id") Long id);

    /** İlk yarı açık yoklama sahiplenmesi: açık devre + henüz yoklanmamış. İki pod'dan yalnız biri 1 alır. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerProbeAt = :at WHERE p.id = :id "
         + "AND p.authBreakerOpenAt = :openAt AND p.authBreakerProbeAt IS NULL")
    int claimFirstAuthProbe(@Param("id") Long id, @Param("openAt") String openAt, @Param("at") String at);

    /** Sonraki yoklama sahiplenmesi: önceki yoklama damgası okunduğu gibi duruyorsa. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerProbeAt = :at WHERE p.id = :id "
         + "AND p.authBreakerOpenAt = :openAt AND p.authBreakerProbeAt = :seen")
    int claimNextAuthProbe(@Param("id") Long id, @Param("openAt") String openAt, @Param("seen") String seen,
                           @Param("at") String at);

    /** Bağlanılmayan ilk yoklamanın hakkını geri verir — damga hâlâ bu sahiplenmeninse NULL'a döner. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerProbeAt = NULL WHERE p.id = :id "
         + "AND p.authBreakerOpenAt = :openAt AND p.authBreakerProbeAt = :claimedAt")
    int releaseFirstAuthProbe(@Param("id") Long id, @Param("openAt") String openAt, @Param("claimedAt") String claimedAt);

    /** Bağlanılmayan sonraki yoklamanın hakkını geri verir — damga hâlâ bu sahiplenmeninse önceki değere döner. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.authBreakerProbeAt = :previous WHERE p.id = :id "
         + "AND p.authBreakerOpenAt = :openAt AND p.authBreakerProbeAt = :claimedAt")
    int releaseNextAuthProbe(@Param("id") Long id, @Param("openAt") String openAt, @Param("claimedAt") String claimedAt,
                             @Param("previous") String previous);

    // ── V-A: bağlantı başına günlük çalıştırma sınırı (İstanbul günü, atomik) ───────────────────────────────────────

    /**
     * Bugünün sayacına bir çalıştırma ekler — sınır doluysa YAZMAZ (0 döner). Gün değiştiyse sayaç 1'den başlar. SET
     * ifadeleri satırın ESKİ değerlerini okur (SQL standardı; PostgreSQL ve H2), koşullu UPDATE satır kilidiyle atomiktir.
     */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.runsToday = CASE WHEN p.runsDay = :today "
         + "THEN COALESCE(p.runsToday, 0) + 1 ELSE 1 END, p.runsDay = :today WHERE p.id = :id "
         + "AND (p.runsDay IS NULL OR p.runsDay <> :today OR COALESCE(p.runsToday, 0) < :limit)")
    int countRun(@Param("id") Long id, @Param("today") String today, @Param("limit") int limit);

    // ── V-A: veritabanı hesabının parola süresi ──────────────────────────────────────────────────────────────────

    /** Okunan parola süresi (durum + bitiş + okunma anı) — yalnız bu kolonlar. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.passwordExpiryState = :state, p.passwordExpiresAt = :expiresAt, "
         + "p.passwordExpiryCheckedAt = :checkedAt WHERE p.id = :id")
    int recordPasswordExpiry(@Param("id") Long id, @Param("state") String state, @Param("expiresAt") String expiresAt,
                             @Param("checkedAt") String checkedAt);

    /** Uyarı adayları (dar satır, kimlik sırasıyla sayfa sayfa — {@code p.id > :afterId}): {@code [id, teamId, name,
     * dbType, host, port, databaseName, passwordExpiresAt, pwNoticeExpiresAt, pwNoticeThreshold, pwNoticeState]} —
     * bitişi {@code :until}'den önce olan EXPIRES hesaplar. Aynı bitiş değeri için en sıkı eşiği (1 gün) zaten
     * sahiplenilmiş satırlar DÖNMEZ: süresi çoktan dolmuş, bildirimi bitmiş eski bağlantılar yeni adayların önünü
     * kesmez (inceleme 2026-12-24). */
    @Query("SELECT p.id, p.teamId, p.name, p.dbType, p.host, p.port, p.databaseName, p.passwordExpiresAt, "
         + "p.pwNoticeExpiresAt, p.pwNoticeThreshold, p.pwNoticeState FROM DbConnectionProfile p "
         + "WHERE p.passwordExpiryState = 'EXPIRES' AND p.passwordExpiresAt IS NOT NULL AND p.passwordExpiresAt <= :until "
         + "AND p.id > :afterId AND (p.pwNoticeExpiresAt IS NULL OR p.pwNoticeThreshold IS NULL "
         + "OR p.pwNoticeExpiresAt <> p.passwordExpiresAt OR p.pwNoticeThreshold > 1) "
         + "ORDER BY p.id")
    List<Object[]> findPasswordNoticeCandidates(@Param("until") String until, @Param("afterId") long afterId,
                                                Pageable page);

    /**
     * Eşik bildirimini SAHİPLENİR (göndermeden önce): aynı bitiş değeri için bu eşik ya da daha sıkısı henüz
     * sahiplenilmediyse ve süren bir gönderim yoksa. 1 = bu çağrı gönderir.
     */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.pwNoticeExpiresAt = :exp, p.pwNoticeThreshold = :threshold, "
         + "p.pwNoticeState = 'SENDING', p.pwNoticeAt = :at WHERE p.id = :id AND p.passwordExpiryState = 'EXPIRES' "
         + "AND p.passwordExpiresAt = :exp AND (p.pwNoticeState IS NULL OR p.pwNoticeState <> 'SENDING') "
         + "AND (p.pwNoticeExpiresAt IS NULL OR p.pwNoticeExpiresAt <> :exp OR p.pwNoticeThreshold IS NULL "
         + "OR p.pwNoticeThreshold > :threshold)")
    int claimPasswordNotice(@Param("id") Long id, @Param("exp") String exp, @Param("threshold") int threshold,
                            @Param("at") String at);

    /** Gönderim sonucu — yalnız bu sahiplenmenin (damga eşleşir) SENDING satırına. */
    @Transactional
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.pwNoticeState = :state WHERE p.id = :id AND p.pwNoticeState = 'SENDING' "
         + "AND p.pwNoticeAt = :claimAt")
    int finishPasswordNotice(@Param("id") Long id, @Param("claimAt") String claimAt, @Param("state") String state);

    /** Eskimiş SENDING sahiplenmeleri: {@code [id, teamId, name, pwNoticeAt, pwNoticeThreshold]}. */
    @Query("SELECT p.id, p.teamId, p.name, p.pwNoticeAt, p.pwNoticeThreshold FROM DbConnectionProfile p "
         + "WHERE p.pwNoticeState = 'SENDING' AND p.pwNoticeAt < :cutoff ORDER BY p.id")
    List<Object[]> findStalePasswordNotices(@Param("cutoff") String cutoff);

    /** Takım taşıma (TeamAdminService.moveAll) — bağlantılar izlemelerle birlikte taşınır. Çağıranda @Transactional. */
    @Modifying
    @Query("UPDATE DbConnectionProfile p SET p.teamId = :to WHERE p.teamId = :from")
    int moveTeam(@Param("from") Long from, @Param("to") Long to);
}
