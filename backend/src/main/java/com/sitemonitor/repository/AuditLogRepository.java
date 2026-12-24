package com.sitemonitor.repository;

import com.sitemonitor.model.AuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * APPEND-ONLY denetim deposu. Bilerek {@code JpaRepository} DEĞİL, çıplak {@link Repository} genişletir —
 * böylece {@code delete*} / genel {@code saveAll}/update yüzeyi uygulamaya HİÇ AÇILMAZ (kurcalanamazlık).
 * İzin verilenler: yeni kayıt {@link #save} (insert), okuma sorguları, ve YALNIZ geo/PTR kolonlarını güncelleyen
 * dar {@link #updateGeo} (çekirdek/hash alanlarına dokunamaz → hash zinciri kırılmaz). Retention silmesi
 * uygulama repo'sundan değil, {@code SchedulerService.cleanupOldLogs} JDBC'sinden yapılır.
 */
public interface AuditLogRepository extends Repository<AuditLog, Long> {

    // ── Yazma: yalnız insert + dar geo update ────────────────────────────────────
    AuditLog save(AuditLog entry);

    Optional<AuditLog> findById(Long id);

    /** Geo/PTR zenginleştirmesi — hash'e girmeyen kolonlar; async backfill. Çekirdek alanlara dokunmaz. */
    @Modifying
    @Transactional
    @Query("UPDATE AuditLog a SET a.ipCountry = :country, a.ipCity = :city, a.ipOrg = :org, " +
           "a.ipReverseHost = :host WHERE a.id = :id")
    int updateGeo(@Param("id") Long id, @Param("country") String country, @Param("city") String city,
                  @Param("org") String org, @Param("host") String host);

    // ── Hash zinciri ─────────────────────────────────────────────────────────────
    /**
     * Zincirin ucu (en yüksek seq'li ZİNCİRLİ satır) — persist() bir sonraki seq/prev_hash'i buradan alır.
     *
     * <p>{@code seq IS NOT NULL} ŞART (2026-10-23 prod hatası): PostgreSQL {@code ORDER BY seq DESC}'te NULL'ları ÖNE koyar.
     * Zincirden önce yazılmış (seq NULL) eski satırları hâlâ tutan veritabanında eski {@code findTopByOrderBySeqDesc} hep o
     * satırlardan birini "son" sanıyordu: 2026-07-28'den beri her yeni satır {@code seq = 1} + {@code prev_hash = GENESIS}
     * aldı, doğrulama ikinci seq-1 satırında kırıldı ve {@code ux_audit_seq} hiç kurulamadı. H2 NULL'ları SONA koyduğu için
     * hiçbir test görmedi ({@code AuditChainNullsFirstH2Test} H2'yi {@code DEFAULT_NULL_ORDERING=HIGH} ile PostgreSQL gibi
     * sıralatır).
     *
     * <p>Eşitlik kırıcı ({@code , id DESC}) YOK (inceleme F1): {@code idx_audit_seq(seq)} onu taşımaz; bozuk veritabanının
     * istatistiği ("zincirli satırların hepsi seq 1") ile PostgreSQL planlayıcısı her denetim yazımında — küme genelindeki
     * zincir kilidini tutarken — bütün zincirli satırları okuyup sıralıyordu (1 M satırda ~190 ms). Bu hâliyle tek satırlık
     * geriye indeks taraması ({@code seq IS NOT NULL} indeks koşulu); aynı en yüksek seq'li satırlar yalnız bozuk dönemde
     * (doğrulanamaz) ya da bir çatalda (zaten kırık) olur. Kapı: {@code AuditChainPostgresTest.tailQueryPlan_*}.
     */
    Optional<AuditLog> findTopBySeqIsNotNullOrderBySeqDesc();

    /**
     * EN ESKİ zincir yeniden başlatma satırı ({@code AUDIT_CHAIN_RESTART}) — doğrulamanın başladığı yer; yoksa boş. Meşru
     * olarak yalnız biri yazılır; en eskiden başlamak sonradan eklenmiş sahte bir ikincisini kırık gösterir.
     */
    Optional<AuditLog> findTopByEventTypeAndSeqIsNotNullOrderBySeqAsc(String eventType);

    /** En düşük seq'li KALAN zincirli satır — yeniden başlatma yoksa doğrulamanın çapası (saklama silmesinden sonra da). */
    Optional<AuditLog> findTopBySeqIsNotNullOrderBySeqAsc();

    /**
     * Doğrulanan bölüm: {@code seq >= from}, seq sırasıyla sayfalı ({@code idx_audit_seq} ileri taranır). ESKİ (OFSET)
     * yol — H paketi B2'den beri yalnız kıyas testi kullanır; doğrulama {@link #findChainPageFrom} ile anahtar-küme sayfalar.
     */
    List<AuditLog> findBySeqGreaterThanEqualOrderBySeqAsc(Long seq, Pageable pageable);

    /** Doğrulama sayfasının satır sınırı: {@code 1000} yeni satır + önceki sayfanın son satırı (örtüşme). */
    int CHAIN_PAGE_FETCH = 1001;

    /**
     * Doğrulama sayfası — ANAHTAR-KÜME (H paketi B2, 2026-11-26; bağımsız inceleme aynı gün): {@code seq >= :seq} olan en
     * çok {@value #CHAIN_PAGE_FETCH} zincirli satır, YALNIZ {@code seq} sırasıyla. OFSET sayfalama
     * ({@link #findBySeqGreaterThanEqualOrderBySeqAsc}) her sayfada baştan o kadar satırı okuyup atıyordu. Eşitlik kırıcı
     * ({@code , id}) YOK (uç sorgusundaki inceleme F1 tuzağı): {@code idx_audit_seq(seq)} onu taşımaz; bozuk zincirin
     * istatistiği ("hepsi seq 1") ile planlayıcı her sayfada tüm aralığı okuyup sıralardı. Sınır SABİT (parametre değil) —
     * genel planda da küçük bir oran: dizin ileri taranır, sıralama yok (kapı {@code AuditChainPostgresTest.verifyPagePlan_*}).
     * Aynı seq'li iki satır meşru zincirde olmaz; doğrulayıcı her sayfayı bir önceki sayfanın son satırıyla örtüştürür
     * (o satırı kimliğiyle atlar) ve aynı seq'i ikinci kez görünce zinciri o seq'te kırık sayar — sayfa sınırındaki bir
     * çatal da atlanmaz.
     */
    @Query(value = "SELECT * FROM audit_log WHERE seq >= :seq ORDER BY seq ASC LIMIT " + CHAIN_PAGE_FETCH,
            nativeQuery = true)
    List<AuditLog> findChainPageFrom(@Param("seq") Long seq);

    /** Doğrulanan bölümün DIŞINDA kalan zincirli satır sayısı ({@code seq < from}; seq'siz eski satırlar sayılmaz). */
    long countBySeqLessThan(Long seq);
    /** Yapılandırma sağlığı kartı (2026-09-12): son SMTP_TEST / LDAP_TEST sonucu. */
    Optional<AuditLog> findTopByEventTypeOrderByEventTimeDesc(String eventType);

    /** Doğrulama için zincirlenmiş (seq'i olan) satırları seq sırasıyla sayfalı okur (legacy null-seq hariç). */
    List<AuditLog> findBySeqNotNullOrderBySeqAsc(Pageable pageable);

    // ── Anomali/analitik okuma (mevcut) ──────────────────────────────────────────
    @Query("SELECT COUNT(a) > 0 FROM AuditLog a WHERE a.actor = :actor AND a.ipAddress = :ip AND a.outcome = 'SUCCESS' AND a.eventType = 'LOGIN'")
    boolean existsSuccessfulLoginFromIp(@Param("actor") String actor, @Param("ip") String ip);

    @Query("SELECT a FROM AuditLog a WHERE a.actor = :actor AND a.eventType = 'LOGIN' AND a.outcome = 'SUCCESS' AND a.eventTime > :since ORDER BY a.eventTime DESC")
    List<AuditLog> findRecentSuccessfulLogins(@Param("actor") String actor, @Param("since") String since);

    /**
     * Giriş sayfası kullanım istatistikleri (2026-10-04): {@code since}'ten beri BAŞARILI giriş yapan FARKLI kullanıcı
     * sayısı (aktör harf duyarsız — kanonik ad; parola, AD, kod ve beni-hatırla dönüşü hepsi {@code LOGIN}/SUCCESS).
     * Tek COUNT ({@code idx_audit_type_time}); ad/satır taşınmaz.
     */
    @Query("SELECT COUNT(DISTINCT LOWER(a.actor)) FROM AuditLog a WHERE a.eventType = 'LOGIN' AND a.outcome = 'SUCCESS'"
            + " AND a.actor IS NOT NULL AND a.eventTime >= :since")
    long countDistinctLoginActorsSince(@Param("since") String since);

    /** Kaba kuvvet sayacı. Kilitliyken gelen denemeler (outcome BLOCKED — {@code recordRateLimited}) SAYILMAZ
     *  (prod kapısı 2026-09-25, O-2): sayılınca saldırgan kilit süresince deneyerek bir sonraki kademeyi ve
     *  sonunda kalıcı kilidi hızla tetikliyordu. */
    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.actor = :actor AND a.eventType = 'LOGIN_FAILED' AND a.eventTime > :since"
            + " AND (a.outcome IS NULL OR a.outcome <> 'BLOCKED')")
    long countRecentFailedLogins(@Param("actor") String actor, @Param("since") String since);

    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.eventTime > :since")
    long countEventsSince(@Param("since") String since);

    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.anomalyFlags IS NOT NULL AND a.anomalyFlags <> '' AND a.eventTime > :since")
    long countAnomaliesSince(@Param("since") String since);

    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.eventTime > :since")
    long countFailedLoginsSince(@Param("since") String since);

    // ── Başarısız-login anomali detektörü için toplu (aggregate) sorgular — hepsi salt-okunur ──
    /** Verilen (from, to] penceresindeki toplam başarısız login (taban/karşılaştırma için). */
    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.eventTime > :from AND a.eventTime <= :to")
    long countFailedLoginsBetween(@Param("from") String from, @Param("to") String to);

    /** Hesap-bazlı: pencere içinde en çok hedeflenen kullanıcılar (actor, count) — desc. */
    @Query("SELECT a.actor, COUNT(a) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.actor IS NOT NULL AND a.eventTime > :since GROUP BY a.actor ORDER BY COUNT(a) DESC")
    List<Object[]> countFailedByActorSince(@Param("since") String since);

    /** IP-bazlı: pencere içinde en aktif kaynak IP'ler (ip, count) — desc (brute force). */
    @Query("SELECT a.ipAddress, COUNT(a) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.ipAddress IS NOT NULL AND a.eventTime > :since GROUP BY a.ipAddress ORDER BY COUNT(a) DESC")
    List<Object[]> countFailedByIpSince(@Param("since") String since);

    /** IP başına FARKLI kullanıcı sayısı (ip, distinctUsers) — desc (credential stuffing / user enumeration). */
    @Query("SELECT a.ipAddress, COUNT(DISTINCT a.actor) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.ipAddress IS NOT NULL AND a.actor IS NOT NULL AND a.eventTime > :since GROUP BY a.ipAddress ORDER BY COUNT(DISTINCT a.actor) DESC")
    List<Object[]> countDistinctUsersPerIpSince(@Param("since") String since);

    /** Hesap başına FARKLI IP sayısı (actor, distinctIps) — desc (dağıtık saldırı). */
    @Query("SELECT a.actor, COUNT(DISTINCT a.ipAddress) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.actor IS NOT NULL AND a.ipAddress IS NOT NULL AND a.eventTime > :since GROUP BY a.actor ORDER BY COUNT(DISTINCT a.ipAddress) DESC")
    List<Object[]> countDistinctIpsPerActorSince(@Param("since") String since);

    /** Failure-reason önekine (makine kodu) göre sayım — satır çekmeden dağılım (BAD_PASSWORD:%, UNKNOWN_USER:% …). */
    @Query("SELECT COUNT(a) FROM AuditLog a WHERE a.eventType = 'LOGIN_FAILED' AND a.failureReason LIKE :like AND a.eventTime > :from AND a.eventTime <= :to")
    long countFailedByReasonLikeBetween(@Param("like") String like, @Param("from") String from, @Param("to") String to);

    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since ORDER BY a.eventTime ASC")
    List<AuditLog> findLoginEventsSince(@Param("types") List<String> types, @Param("since") String since);

    /**
     * Kullanıcı etkinliği özeti (2026-12-24 perf): login satırlarının YALNIZ özetin okuduğu sütunları — tam varlık
     * (detail / changes TEXT dahil) yüklenmez. Sütun sırası {@code UserActivityService.LOGIN_ROW_COLUMNS} ile aynı:
     * [0 id, 1 eventTime, 2 eventType, 3 actor, 4 actorTeamId, 5 actorRole, 6 ipAddress, 7 ipCountry, 8 ipCity,
     * 9 ipOrg, 10 ipReverseHost, 11 userAgent, 12 outcome, 13 failureReason, 14 anomalyFlags].
     */
    @Query("SELECT a.id, a.eventTime, a.eventType, a.actor, a.actorTeamId, a.actorRole, a.ipAddress, a.ipCountry,"
         + " a.ipCity, a.ipOrg, a.ipReverseHost, a.userAgent, a.outcome, a.failureReason, a.anomalyFlags"
         + " FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since ORDER BY a.eventTime ASC, a.id ASC")
    List<Object[]> findLoginRowsSince(@Param("types") List<String> types, @Param("since") String since);

    /**
     * Aktif oturumların LOGIN satırları TEK sorguda (2026-12-24 perf; eskiden aktif kullanıcı başına bir sorgu).
     * Eşleştirme (aktör, oturum) çiftiyle Java'da yapılır. Sütunlar: [0 actor, 1 sessionId, 2 eventTime, 3 id,
     * 4 ipAddress, 5 ipCountry, 6 ipCity, 7 ipOrg, 8 userAgent].
     */
    @Query("SELECT a.actor, a.sessionId, a.eventTime, a.id, a.ipAddress, a.ipCountry, a.ipCity, a.ipOrg, a.userAgent"
         + " FROM AuditLog a WHERE a.eventType = 'LOGIN' AND a.actor IN :actors AND a.sessionId IN :sessionIds")
    List<Object[]> findSessionLoginRows(@Param("actors") java.util.Collection<String> actors,
                                        @Param("sessionIds") java.util.Collection<String> sessionIds);

    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :from AND a.eventTime <= :to ORDER BY a.eventTime ASC")
    List<AuditLog> findLoginEventsBetween(@Param("types") List<String> types,
                                          @Param("from") String from, @Param("to") String to);

    /**
     * Esnek login serisi (2026-12-24): satır taşımadan UTC SAAT × sonuç sayıları ({@code [yyyy-MM-ddTHH, outcome, count]}).
     * İstanbul tam saat farkında olduğu için UTC saat kovası İstanbul saat / gün kovasına birebir katlanır. Uzunluk bir
     * LİTERAL (SELECT ve GROUP BY'da aynı ifade — PostgreSQL bağlı parametreyi farklı ifade sayar).
     */
    @Query("SELECT SUBSTRING(a.eventTime, 1, 13), a.outcome, COUNT(a) FROM AuditLog a"
         + " WHERE a.eventType IN :types AND a.eventTime >= :from AND a.eventTime <= :to"
         + " GROUP BY SUBSTRING(a.eventTime, 1, 13), a.outcome")
    List<Object[]> countLoginOutcomesByHourBetween(@Param("types") List<String> types,
                                                   @Param("from") String from, @Param("to") String to);

    /** Dakika granülaritesi için aynı sayım ({@code [yyyy-MM-ddTHH:mm, outcome, count]}). */
    @Query("SELECT SUBSTRING(a.eventTime, 1, 16), a.outcome, COUNT(a) FROM AuditLog a"
         + " WHERE a.eventType IN :types AND a.eventTime >= :from AND a.eventTime <= :to"
         + " GROUP BY SUBSTRING(a.eventTime, 1, 16), a.outcome")
    List<Object[]> countLoginOutcomesByMinuteBetween(@Param("types") List<String> types,
                                                     @Param("from") String from, @Param("to") String to);

    /**
     * Kullanıcı zaman çizelgesi (2026-12-24): YALNIZ bu kişinin login satırları, en yeni önce, sınırlı (harf duyarsız
     * aktör; çağıran küçük harfe çevirir — PostgreSQL'de {@code idx_audit_lower_actor_type_time}). Eskiden 30 günün
     * TÜM kullanıcı satırları entity olarak yükleniyor ve Java'da süzülüyordu.
     */
    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since AND LOWER(a.actor) = :actor"
         + " ORDER BY a.eventTime DESC, a.id DESC LIMIT :limit")
    List<AuditLog> findLoginEventsForActorSince(@Param("types") List<String> types, @Param("since") String since,
                                                @Param("actor") String actor, @Param("limit") int limit);

    /** Aynı kişinin sonuç başına sayısı ({@code [outcome, count]}) — satır sınırından bağımsız, kesin toplamlar. */
    @Query("SELECT a.outcome, COUNT(a) FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since"
         + " AND LOWER(a.actor) = :actor GROUP BY a.outcome")
    List<Object[]> countLoginOutcomesForActorSince(@Param("types") List<String> types, @Param("since") String since,
                                                   @Param("actor") String actor);

    /** Aynı kişinin farklı IP sayısı (null IP sayılmaz). */
    @Query("SELECT COUNT(DISTINCT a.ipAddress) FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since"
         + " AND LOWER(a.actor) = :actor AND a.ipAddress IS NOT NULL")
    long countDistinctIpsForActorSince(@Param("types") List<String> types, @Param("since") String since,
                                       @Param("actor") String actor);

    Optional<AuditLog> findTopByActorAndSessionIdOrderByEventTimeDesc(String actor, String sessionId);

    /** Oturumun LOGIN satırı — oturum süresi bunun zamanından hesaplanır (aynı oturumdaki sonraki denetim
     *  satırları, ör. anomali onayı, "login zamanını" ileri kaydırmasın — 2026-09-13). */
    Optional<AuditLog> findTopByActorAndSessionIdAndEventTypeOrderByEventTimeDesc(String actor, String sessionId, String eventType);

    Optional<AuditLog> findTopByActorAndEventTypeAndOutcomeOrderByEventTimeDesc(
            String actor, String eventType, String outcome);

    // ── Filtreli okuma (admin) ───────────────────────────────────────────────────
    @Query("SELECT a FROM AuditLog a WHERE " +
           "(:actor IS NULL OR LOWER(a.actor) LIKE :actor) AND " +
           "(:eventType IS NULL OR a.eventType = :eventType) AND " +
           "(:outcome IS NULL OR a.outcome = :outcome) AND " +
           "(:since IS NULL OR a.eventTime >= :since) AND " +
           "(:until IS NULL OR a.eventTime <= :until) AND " +
           "(:anomalyOnly = false OR (a.anomalyFlags IS NOT NULL AND a.anomalyFlags <> '')) " +
           "ORDER BY a.eventTime DESC, a.id DESC")
    Page<AuditLog> findFiltered(
        @Param("actor") String actor,
        @Param("eventType") String eventType,
        @Param("outcome") String outcome,
        @Param("since") String since,
        @Param("until") String until,
        @Param("anomalyOnly") boolean anomalyOnly,
        Pageable pageable);

    // ── Gelişmiş filtre + kaynak/aktör geçmişi (Batch C) ─────────────────────────

    /**
     * Zengin filtre: aktör(LIKE)/actorId(exact)/çoklu-eventType/kaynak-tür+id/outcome/ip/tarih/anomali/serbest-metin.
     *
     * <p><b>Ekip kapsamı (2026-09-25, kullanıcı kararı "tüm olaylar, tam ayrıntı").</b> {@code scopeAll} true ise
     * (global admin / AUDIT) kısıt yok. Aksi hâlde satır yalnız AKTÖRÜ ekip arkadaşıysa döner: olay anındaki takımı
     * ({@code actorTeamId}) kapsamda, ya da kimliği / küçük harf kullanıcı adı kapsamdaki takımların üyeleri
     * arasında (takımı sonradan değişen üye ve kimliksiz giriş olayları için). Boş listeler kukla değerle gelir
     * ({@code TeamActorScope}).
     *
     * <p><b>ADMIN / AUDIT aktörleri ekip kapsamına GİRMEZ</b> (kullanıcı kararı 2026-09-25, regresyon R2): takımı
     * olan bir yönetici ya da denetçinin başka takımlara dair eylemleri (kullanıcı kaydı diff'leri, ayarlar, SQL)
     * o takıma akmasın. Bu satırlar yalnız tam kapsamda (global admin / AUDIT) görünür.
     */
    @Query("SELECT a FROM AuditLog a WHERE " +
           "(:scopeAll = TRUE OR ((a.actorRole IS NULL OR a.actorRole NOT IN ('ADMIN', 'AUDIT')) AND " +
           " (a.actorTeamId IN :scopeTeamIds OR a.actorId IN :scopeActorIds OR LOWER(a.actor) IN :scopeActorNames))) AND " +
           "(:actor IS NULL OR LOWER(a.actor) LIKE :actor) AND " +
           "(:actorId IS NULL OR a.actorId = :actorId) AND " +
           "(:typeFilter = FALSE OR a.eventType IN :types) AND " +
           "(:resourceType IS NULL OR a.resourceType = :resourceType) AND " +
           "(:resourceId IS NULL OR a.resourceId = :resourceId) AND " +
           "(:outcome IS NULL OR a.outcome = :outcome) AND " +
           "(:ip IS NULL OR a.ipAddress = :ip) AND " +
           "(:since IS NULL OR a.eventTime >= :since) AND " +
           "(:until IS NULL OR a.eventTime <= :until) AND " +
           "(:anomalyOnly = false OR (a.anomalyFlags IS NOT NULL AND a.anomalyFlags <> '')) AND " +
           "(:q IS NULL OR LOWER(a.actor) LIKE :q OR LOWER(a.resourceId) LIKE :q OR LOWER(a.detail) LIKE :q OR LOWER(a.changes) LIKE :q) " +
           "ORDER BY a.eventTime DESC, a.id DESC")
    Page<AuditLog> findAdvanced(
        @Param("actor") String actor, @Param("actorId") Long actorId,
        @Param("typeFilter") boolean typeFilter, @Param("types") List<String> types,
        @Param("resourceType") String resourceType, @Param("resourceId") String resourceId,
        @Param("outcome") String outcome, @Param("ip") String ip,
        @Param("since") String since, @Param("until") String until,
        @Param("anomalyOnly") boolean anomalyOnly, @Param("q") String q,
        @Param("scopeAll") boolean scopeAll, @Param("scopeTeamIds") Collection<Long> scopeTeamIds,
        @Param("scopeActorIds") Collection<Long> scopeActorIds, @Param("scopeActorNames") Collection<String> scopeActorNames,
        Pageable pageable);

    /** Bir kaynağın tüm geçmişi ("bu izlemeye kim ne yaptı"). */
    List<AuditLog> findByResourceTypeAndResourceIdOrderByEventTimeDesc(String resourceType, String resourceId, Pageable pageable);

    /**
     * Belirli kaynakların belirli türdeki olayları (2026-11-13: bildirim grubu GÜNCELLEME satırları → toplu taşıma izi;
     * geçmişteki her satırın takımı kendi zamanına göre çözülür). Sıra çağıranda (kimliğe göre) kurulur.
     */
    List<AuditLog> findByResourceTypeAndEventTypeAndResourceIdIn(String resourceType, String eventType,
                                                                 Collection<String> resourceIds, Pageable pageable);

    /**
     * Taşıma izi (2026-11-13 son inceleme): yalnız {@code changes} metni verilen parçayı (ör. {@code "teamId"}) içeren
     * güncelleme satırları — tavan sık düzenlemeli kaynaklarda taşıma DIŞI satırlarla dolmasın. Sıralama çağıranın
     * Pageable'ından (en yeni önce).
     */
    List<AuditLog> findByResourceTypeAndEventTypeAndResourceIdInAndChangesContaining(String resourceType, String eventType,
                                                                                   Collection<String> resourceIds,
                                                                                   String changesPart, Pageable pageable);

    /** Bir kaynak TÜRÜNÜN tüm geçmişi (ör. tüm RETENTION_POLICY değişiklikleri). */
    List<AuditLog> findByResourceTypeOrderByEventTimeDesc(String resourceType, Pageable pageable);

    /** Yönetim Paneli değişiklik geçmişi (2026-09-20): kaynak + olay türü beyaz listesi, sayfalı (toplam sayı gerçek). */
    org.springframework.data.domain.Page<AuditLog> findByResourceTypeAndEventTypeIn(String resourceType, java.util.Collection<String> eventTypes, Pageable pageable);
    org.springframework.data.domain.Page<AuditLog> findByResourceTypeAndResourceIdAndEventTypeIn(String resourceType, String resourceId, java.util.Collection<String> eventTypes, Pageable pageable);

    /**
     * Çapraz yönetim değişiklik akışı (2026-11-13): yönetim alanlarının olay türleri (birleşim) + zaman alt sınırı, en
     * yeniden ({@code idx_audit_type_time}). Global görücüde sayfalı (toplam gerçek); kapsamlı görüntüleyicide pencere.
     */
    @Query(value = "SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since ORDER BY a.eventTime DESC, a.id DESC",
           countQuery = "SELECT COUNT(a) FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since")
    org.springframework.data.domain.Page<AuditLog> findAdminFeed(@Param("types") Collection<String> types,
                                                                  @Param("since") String since, Pageable pageable);

    /**
     * Çapraz akışın kapsamlı görüntüleyici penceresi (2026-11-17, performans): {@link #findAdminFeed} ile aynı süzgeç ve sıra,
     * ama LİSTE + {@code LIMIT} — sayfa nesnesinin gereksiz {@code COUNT} sorgusu koşmaz (toplam bellekte süzülen satırlardan).
     */
    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since ORDER BY a.eventTime DESC, a.id DESC LIMIT :limit")
    List<AuditLog> findAdminFeedWindow(@Param("types") Collection<String> types, @Param("since") String since,
                                       @Param("limit") int limit);

    /** Kapsamlı pencere — tek kişinin değişiklikleri ({@link #findAdminFeedByActor} ile aynı süzgeç ve sıra, COUNT'suz). */
    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since AND LOWER(a.actor) = :actor"
         + " ORDER BY a.eventTime DESC, a.id DESC LIMIT :limit")
    List<AuditLog> findAdminFeedWindowByActor(@Param("types") Collection<String> types, @Param("since") String since,
                                              @Param("actor") String actor, @Param("limit") int limit);

    /** Çapraz akış — tek kişinin değişiklikleri (harf duyarsız aktör; çağıran küçük harfe çevirir). */
    @Query(value = "SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since AND LOWER(a.actor) = :actor"
                 + " ORDER BY a.eventTime DESC, a.id DESC",
           countQuery = "SELECT COUNT(a) FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since AND LOWER(a.actor) = :actor")
    org.springframework.data.domain.Page<AuditLog> findAdminFeedByActor(@Param("types") Collection<String> types,
                                                                         @Param("since") String since,
                                                                         @Param("actor") String actor, Pageable pageable);

    /** Bir kullanıcının tüm eylemleri. */
    List<AuditLog> findByActorIdOrderByEventTimeDesc(Long actorId, Pageable pageable);

    /**
     * İzleme geçmişi geri doldurması (tek seferlik) — verilen olay türlerinin TAMAMI, EN ESKİDEN
     * yeniye. Sıra önemli: kaydı ilk oluşturan aktör en eski CREATE satırından okunur.
     */
    List<AuditLog> findByEventTypeInOrderByEventTimeAsc(java.util.Collection<String> eventTypes);

    /** Aynı istekten doğan ilişkili olaylar. */
    List<AuditLog> findByCorrelationIdOrderBySeqAsc(String correlationId);

    /**
     * Ayarlar → Giriş Yöntemleri "son kodla giriş etkinliği" (2026-10-02): kodla giriş olay türleri + kodla yapılmış
     * başarılı giriş ({@code LOGIN}, ayrıntıda {@code "method":"OTP_…"}) + doğru koddan sonra reddedilen giriş
     * ({@code LOGIN_FAILED}, nedende {@code (OTP_…)}). En yeniden; çağıran sayfa boyunu (≤ 20) verir.
     */
    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types"
            + " OR (a.eventType = 'LOGIN' AND a.detail LIKE '%\"method\":\"OTP_%')"
            + " OR (a.eventType = 'LOGIN_FAILED' AND a.failureReason LIKE '%(OTP_%')"
            + " ORDER BY a.eventTime DESC, a.id DESC")
    List<AuditLog> findRecentOtpActivity(@Param("types") Collection<String> types, Pageable pageable);

    /**
     * Giriş İSTATİSTİKLERİ (2026-10-03, Giriş Yöntemleri → İstatistikler) — pencerenin giriş olaylarının DAR izdüşümü
     * (tür, zaman, aktör, sonuç, neden, ayrıntı), en yeniden. TEK sorgu ({@code idx_audit_type_time}); çağıran sayfa
     * boyuyla tavanlar (tavan + 1 → {@code truncated}). Satır başına / gün başına sorgu YOK.
     */
    @Query("SELECT a.eventType, a.eventTime, a.actor, a.outcome, a.failureReason, a.detail FROM AuditLog a"
            + " WHERE a.eventType IN :types AND a.eventTime >= :since ORDER BY a.eventTime DESC, a.id DESC")
    List<Object[]> findLoginStatRows(@Param("types") Collection<String> types, @Param("since") String since, Pageable page);

    /** Giriş istatistikleri: aralıktaki tür başına adet + farklı aktör sayısı (önceki dönem karşılaştırması, kesin toplam). */
    @Query("SELECT a.eventType, COUNT(a), COUNT(DISTINCT LOWER(a.actor)) FROM AuditLog a"
            + " WHERE a.eventType IN :types AND a.eventTime >= :from AND a.eventTime < :to GROUP BY a.eventType")
    List<Object[]> countLoginStatTypes(@Param("types") Collection<String> types, @Param("from") String from,
                                       @Param("to") String to);

    /** Giriş istatistikleri: TEK kullanıcının pencere içi giriş olayları (harf duyarsız aktör), en yeniden; çağıran tavanlar. */
    @Query("SELECT a FROM AuditLog a WHERE a.eventType IN :types AND a.eventTime >= :since AND LOWER(a.actor) = :actor"
            + " ORDER BY a.eventTime DESC, a.id DESC")
    List<AuditLog> findLoginStatEventsForActor(@Param("types") Collection<String> types, @Param("since") String since,
                                               @Param("actor") String actorLower, Pageable page);

    /** Özet: pencere içi olay-türü dağılımı. */
    @Query("SELECT a.eventType, COUNT(a) FROM AuditLog a WHERE a.eventTime > :since GROUP BY a.eventType ORDER BY COUNT(a) DESC")
    List<Object[]> countByEventTypeSince(@Param("since") String since);

    /** Özet: pencere içi sonuç (SUCCESS/FAILURE/BLOCKED) dağılımı. */
    @Query("SELECT a.outcome, COUNT(a) FROM AuditLog a WHERE a.eventTime > :since GROUP BY a.outcome")
    List<Object[]> countByOutcomeSince(@Param("since") String since);

    /** Özet: en aktif aktörler. */
    @Query("SELECT a.actor, COUNT(a) FROM AuditLog a WHERE a.eventTime > :since AND a.actor IS NOT NULL GROUP BY a.actor ORDER BY COUNT(a) DESC")
    List<Object[]> topActorsSince(@Param("since") String since, Pageable pageable);

    /** Özet: günlük olay yoğunluğu (zaman-yoğunluğu grafiği). eventTime ISO string → ilk 10 karakter = gün (yyyy-MM-dd). */
    @Query("SELECT SUBSTRING(a.eventTime, 1, 10), COUNT(a) FROM AuditLog a WHERE a.eventTime > :since GROUP BY SUBSTRING(a.eventTime, 1, 10) ORDER BY SUBSTRING(a.eventTime, 1, 10)")
    List<Object[]> countByDaySince(@Param("since") String since);

    /**
     * findFiltered ile aynı ama actor tam (case-insensitive) eşleşme — bir kullanıcı adı başkasının
     * alt-dizesi olsa bile karışmasın. /api/me/audit'i besler.
     */
    // ── Cihaz Geçmişi ekranı (self-scope) ────────────────────────────────────────
    //
    // findOwnFiltered ile AYNI güvenlik deseni: actor TAM ve case-insensitive eşleşir
    // (LOWER) — bir kullanıcı adı başkasının alt-dizesi olsa bile karışmaz. Yeni TABLO
    // AÇILMADI: giriş geçmişinin kaynağı audit_log'dur, dolayısıyla ufku
    // `site.monitor.audit.retention-days` ile sınırlıdır (arayüzde not edilir).

    /** Giriş zaman çizelgesi. {@code failed=false} → yalnız LOGIN, {@code true} → yalnız LOGIN_FAILED. */
    @Query("SELECT a FROM AuditLog a WHERE LOWER(a.actor) = :actor "
         + "AND a.eventType = :eventType ORDER BY a.eventTime DESC, a.id DESC")
    Page<AuditLog> findOwnLogins(@Param("actor") String actor,
                                 @Param("eventType") String eventType,
                                 Pageable pageable);

    /** Kullanıcının EN SON başarılı girişi — "Bu cihaz" kartının IP/konum/zaman kaynağı. */
    @Query("SELECT a FROM AuditLog a WHERE LOWER(a.actor) = :actor "
         + "AND a.eventType = 'LOGIN' AND a.outcome = 'SUCCESS' ORDER BY a.eventTime DESC LIMIT 1")
    Optional<AuditLog> findLatestOwnLogin(@Param("actor") String actor);

    /** Tek satır self-scope doğrulaması — "bu girişi ben yapmadım" akışında IDOR kapısı. */
    @Query("SELECT a FROM AuditLog a WHERE a.id = :id AND LOWER(a.actor) = :actor")
    Optional<AuditLog> findOwnById(@Param("id") Long id, @Param("actor") String actor);

    /**
     * E1: kullanıcının GEÇMİŞTE giriş yaptığı FARKLI User-Agent dizeleri.
     *
     * <p>"Yeni cihaz" tespiti neden HAM UA eşitliğiyle YAPILMAZ: tarayıcı her güncellendiğinde
     * ham dize değişir ({@code Chrome/120} → {@code Chrome/121}), yani ham karşılaştırma her
     * tarayıcı güncellemesinde "yeni cihaz" der ve kullanıcıyı yanlış alarma boğar. Çağıran bu
     * listeyi {@link com.sitemonitor.service.UserAgentSummary} özetine indirger ("Windows ·
     * Chrome") ve karşılaştırmayı ONUN üzerinden yapar — sürümden bağımsız, kararlı.
     *
     * <p>DISTINCT olduğu için küme küçüktür (kullanıcı başına birkaç tarayıcı).
     */
    @Query("SELECT DISTINCT a.userAgent FROM AuditLog a WHERE LOWER(a.actor) = :actor "
         + "AND a.eventType = 'LOGIN' AND a.outcome = 'SUCCESS' "
         + "AND a.userAgent IS NOT NULL AND a.id <> :excludeId")
    List<String> findDistinctLoginUserAgents(@Param("actor") String actor,
                                             @Param("excludeId") Long excludeId);

    @Query("SELECT a FROM AuditLog a WHERE " +
           "LOWER(a.actor) = :actor AND " +
           "(:eventType IS NULL OR a.eventType = :eventType) AND " +
           "(:outcome IS NULL OR a.outcome = :outcome) AND " +
           "(:since IS NULL OR a.eventTime >= :since) AND " +
           "(:until IS NULL OR a.eventTime <= :until) AND " +
           "(:anomalyOnly = false OR (a.anomalyFlags IS NOT NULL AND a.anomalyFlags <> '')) " +
           "ORDER BY a.eventTime DESC, a.id DESC")
    Page<AuditLog> findOwnFiltered(
        @Param("actor") String actor,
        @Param("eventType") String eventType,
        @Param("outcome") String outcome,
        @Param("since") String since,
        @Param("until") String until,
        @Param("anomalyOnly") boolean anomalyOnly,
        Pageable pageable);
}
