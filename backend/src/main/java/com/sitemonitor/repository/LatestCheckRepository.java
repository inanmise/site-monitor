package com.sitemonitor.repository;

import com.sitemonitor.model.LatestCheck;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Set;

public interface LatestCheckRepository extends JpaRepository<LatestCheck, String> {

    List<LatestCheck> findAllByOrderByDomainAsc();

    List<LatestCheck> findByWarningTrueOrStatus(String status);

    /**
     * Uyarılar listesinin TIER adayları (H paketi 2026-11-26, sertifika B1): global {@code warning} bayrağı kalkık OLMAYAN,
     * hatasız ve kalan günü {@code maxDays}'ten (en geniş tier uyarı eşiği) az olan satırlar. Çağıran yalnız bir tier'ın uyarı
     * eşiği global eşiği aştığında sorar ve satırı kendi tier eşiğiyle süzer.
     */
    @Query("SELECT l FROM LatestCheck l WHERE l.daysRemaining <= :maxDays AND (l.warning IS NULL OR l.warning = false) "
         + "AND (l.status IS NULL OR l.status <> 'error')")
    List<LatestCheck> findTierWarningCandidates(@Param("maxDays") int maxDays);

    List<LatestCheck> findByDomainIn(java.util.Collection<String> domains);

    /** Aynı sertifikayı taşıyan alanlar (paylaşılan sertifika penceresi) — tüm tabloyu çekip elemenin yerine (2026-09-22). */
    List<LatestCheck> findByFingerprintIgnoreCase(String fingerprint);

    /** Toplu parmak izi eşleşmesi (manuel sertifika analizi, 2026-10-06) — parmak izleri büyük harf saklanır. */
    List<LatestCheck> findByFingerprintIn(java.util.Collection<String> fingerprints);

    /**
     * Zayıf algoritma adaylarını DB'de filtreler (tüm tabloyu çekmek yerine):
     * eski hash (MD2/MD5/SHA1) veya kısa anahtar (RSA/DSA < 2048, EC < 256; boyu okunamayan / EdDSA / PQC anahtar
     * kısa SAYILMAZ — DATA-13). classifyWeakness ile birebir aynı koşullar — sonuç kümesi değişmez (WeakKeySqlParityTest).
     */
    @Query("""
        SELECT c FROM LatestCheck c
        WHERE upper(c.signatureAlgorithm) LIKE '%MD2%'
           OR upper(c.signatureAlgorithm) LIKE '%MD5%'
           OR upper(c.signatureAlgorithm) LIKE '%SHA1%'
           OR upper(c.signatureAlgorithm) LIKE '%SHA-1%'
           OR (c.publicKeySize > 0 AND c.publicKeySize < 2048
               AND upper(c.publicKeyAlgorithm) NOT LIKE 'EC%'
               AND upper(c.publicKeyAlgorithm) NOT LIKE '%EDDSA%' AND upper(c.publicKeyAlgorithm) NOT LIKE '%ED25519%'
               AND upper(c.publicKeyAlgorithm) NOT LIKE '%ED448%' AND upper(c.publicKeyAlgorithm) NOT LIKE '%ML-DSA%'
               AND upper(c.publicKeyAlgorithm) NOT LIKE '%MLDSA%' AND upper(c.publicKeyAlgorithm) NOT LIKE '%SLH-DSA%'
               AND upper(c.publicKeyAlgorithm) NOT LIKE '%SLHDSA%' AND upper(c.publicKeyAlgorithm) NOT LIKE '%FN-DSA%'
               AND upper(c.publicKeyAlgorithm) NOT LIKE '%FNDSA%'
               AND (upper(c.publicKeyAlgorithm) LIKE '%RSA%' OR upper(c.publicKeyAlgorithm) LIKE '%DSA%'))
           OR (c.publicKeySize > 0 AND upper(c.publicKeyAlgorithm) LIKE 'EC%' AND c.publicKeySize < 256)
        """)
    List<LatestCheck> findWeakAlgorithmCandidates();

    /**
     * Bayat süpürmesinin "taze" kümesi: son kontrolü {@code cutoff}'tan yeni alan adları — YALNIZ alan adı kolonu.
     * 2026-12-25 inceleme (IB): eskiden {@code Set<LatestCheck>} dönüyordu — 5 dk'da bir tüm tablonun GENİŞ satırları (zincir
     * JSON'u, iptal ayrıntısı, HSTS ilkesi …) okunuyor ve {@code @Data} hashCode'u 60+ alan üzerinden kuruluyordu, sadece
     * alan adı kümesi için.
     */
    @Query("SELECT l.domain FROM LatestCheck l WHERE l.checkedAt >= :cutoff")
    Set<String> findDomainsCheckedSince(@Param("cutoff") String cutoff);

    /** Domain rename: envanterde bir kayıt domain alanı değişince çağrılır
     *  — eski domain'in geçmiş kontrol kaydı yeni domain'e taşınır.
     *  Native query çünkü domain @Id ve JPA cache'ini doğrudan bypass etmek
     *  istiyoruz. Caller'da @Transactional zorunlu. */
    @Modifying
    @Query(value = "UPDATE latest_checks SET domain = :newDomain WHERE domain = :oldDomain",
            nativeQuery = true)
    int renameDomain(@Param("oldDomain") String oldDomain, @Param("newDomain") String newDomain);

    /**
     * Derin PQ ölçümü sahiplenmesi (2026-12-24, paket K-A): ölçüm ({@code pq_deep_at}) ve sahiplenme
     * ({@code pq_deep_claim_at}) damgaları yoksa ya da {@code cutoff}'tan eskiyse {@code pq_deep_claim_at = now} yazar.
     * 1 satır = bu pod ölçer; 0 = başka pod / başka tur ölçtü ya da bugün denendi (günde en çok bir ölçüm). Ölçüm zamanına
     * dokunmaz: eski ölçüm ölçüm sürerken de eski kalır.
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE LatestCheck l SET l.pqDeepClaimAt = :now WHERE l.domain = :domain "
         + "AND (l.pqDeepAt IS NULL OR l.pqDeepAt < :cutoff) "
         + "AND (l.pqDeepClaimAt IS NULL OR l.pqDeepClaimAt < :cutoff)")
    int claimPqDeep(@Param("domain") String domain, @Param("now") String now, @Param("cutoff") String cutoff);

    /** Derin PQ ölçümünün sonucu (yalnız bu üç sütun; hafif kontrolün kaydı bunlara dokunmaz). */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE LatestCheck l SET l.pqGroups = :groups, l.pqNodes = :nodes, l.pqDeepAt = :at WHERE l.domain = :domain")
    int writePqDeep(@Param("domain") String domain, @Param("groups") String groups, @Param("nodes") String nodes,
                    @Param("at") String at);

    /** Derin ölçüm alanları (dar okuma): {@code [domain, pq_groups, pq_nodes, pq_deep_at]}. */
    @Query("SELECT l.domain, l.pqGroups, l.pqNodes, l.pqDeepAt FROM LatestCheck l WHERE l.domain IN :domains")
    List<Object[]> findPqDeepRows(@Param("domains") java.util.Collection<String> domains);
}
