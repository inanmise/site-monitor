package com.sitemonitor.repository;

import com.sitemonitor.model.RememberMeToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface RememberMeTokenRepository extends JpaRepository<RememberMeToken, Long> {

    Optional<RememberMeToken> findByToken(String token);

    /** Cihaz Geçmişi ekranı: kullanıcının hatırlanan cihaz(lar)ı. CANONICAL username ile aranır. */
    java.util.List<RememberMeToken> findByUsername(String username);

    @Transactional
    void deleteByToken(String token);

    /** Tek aktif oturum: yeni login'de kullanıcının TÜM remember-me token'larını iptal et
     *  (eski tarayıcı cookie ile sessizce geri dönemesin). */
    @Transactional
    void deleteByUsername(String username);

    /**
     * Cihaz Geçmişi: TEK hatırlanan cihazı iptal eder — sahiplik kontrolü SORGUNUN İÇİNDE.
     *
     * <p>Önce "oku, sahibi mi bak, sonra sil" yapmıyoruz: iki adım arasında satır değişebilir
     * (TOCTOU) ve kod "başkasının satırını sildim mi" sorusunu ancak dolaylı cevaplayabilirdi.
     * Dönen sayı 0 ise satır ya yok ya da başkasının — çağıran İKİSİNİ DE 404 sayar, böylece
     * "bu id var ama senin değil" bilgisi sızmaz.
     *
     * <p>{@code @Transactional} + {@code int} ŞART (RepositoryWriteTransactionGuardTest):
     * türetilmiş silme sorgularına Spring Data kendiliğinden transaction sarmaz ve
     * {@code open-in-view=false} olduğu için çağrı tx'siz düşerdi.
     */
    @Transactional
    int deleteByIdAndUsername(Long id, String username);

    /**
     * Başarılı çerez girişinin "son kullanım" izi — HEDEFLİ güncelleme (2026-12-11). Eskiden okunan varlık bütünüyle
     * {@code save} ediliyordu: okuma ile yazma arasında belirteç silindiyse (çıkış, yönetici sonlandırması, pasifleştirme)
     * {@code merge} satırı YENİDEN ekleyip iptal edilmiş çerezi diriltiyordu. Silinmiş satıra koşullu UPDATE 0 satır döner.
     */
    @Modifying
    @Transactional
    @Query("UPDATE RememberMeToken t SET t.lastUsedAt = :usedAt, t.ipAddress = :ip WHERE t.id = :id")
    int touchUse(@Param("id") Long id, @Param("usedAt") String usedAt, @Param("ip") String ip);

    /**
     * Sürgülü süre (2026-12-11): bitişi yalnız okunan değer hâlâ yerindeyse, belirteç süresi dolmamışsa ve yeni değer daha
     * ileriyse ilerletir. Eşzamanlı iki uzatmadan biri yazar; silinmiş ya da süresi dolmuş belirteç uzatılmaz.
     */
    @Modifying
    @Transactional
    @Query("UPDATE RememberMeToken t SET t.expiresAt = :newExp WHERE t.id = :id AND t.expiresAt = :seen"
            + " AND t.expiresAt > :now AND t.expiresAt < :newExp")
    int extendIfUnchanged(@Param("id") Long id, @Param("seen") long seen, @Param("newExp") long newExp,
                          @Param("now") long now);

    @Modifying
    @Transactional
    @Query("DELETE FROM RememberMeToken t WHERE t.expiresAt < :now")
    void deleteExpired(long now);
}
