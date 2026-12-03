package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(
    name = "alert_events",
    indexes = {
        @Index(name = "idx_ae_domain",           columnList = "domain"),
        @Index(name = "idx_ae_resolved",         columnList = "resolved"),
        @Index(name = "idx_ae_alert_level",      columnList = "alertLevel"),
        @Index(name = "idx_ae_domain_type_open", columnList = "domain,alertType,resolved"),
        @Index(name = "idx_ae_storm_id",         columnList = "stormId")
    }
)
@Data
@NoArgsConstructor
public class AlertEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String domain;

    /** WARNING, HIGH, CRITICAL */
    @Column(nullable = false)
    private String alertLevel;

    /** EXPIRY, CHAIN_BROKEN, REVOKED, MISMATCH */
    @Column(nullable = false)
    private String alertType;

    @Column(columnDefinition = "TEXT")
    private String message;

    private Integer daysRemaining;

    /**
     * Sertifika alarmlarında sertifikanın GERÇEK son geçerlilik anı (UTC, {@code yyyy-MM-ddTHH:mm:ss}),
     * alarm açılırken damgalanır; eskalasyon/re-alert sonuç taşıyorsa güncellenir. Eskiden arayüz
     * {@code created_at + days_remaining} ile YENİDEN HESAPLIYORDU: days_remaining sonradan
     * güncellenip created_at sabit kaldığından kapalı alarm kartı 18 gün erken, saati hep ":00"
     * bir tarih gösteriyordu (2026-09-10). Eski satırlarda NULL — AdminController.enrichAlerts
     * LatestCheck'ten geri doldurur. Diğer izleme türlerinde null.
     */
    @Column(name = "not_after")
    private String notAfter;

    /** Sorumlu takım — özellikle serbest-form izleme (keyword/ping) çözüm bildiriminde alıcıyı
     *  (yalnız takım) buradan bulmak için (url/host envanterde olmadığından). Oluşturulurken doldurulur. */
    private Long teamId;

    @Column(columnDefinition = "TEXT")
    private String notifiedContacts;

    /** Alarm anı context snapshot'ı (JSON) — özellikle keyword/ping çözüldü e-postasında
     *  hangi kelime/koşul/ne bulundu detayını göstermek için (url/host envanterde yok). */
    @Column(name = "context_json", columnDefinition = "TEXT")
    private String contextJson;

    @Column(nullable = false)
    private Boolean acknowledged = false;

    private String acknowledgedBy;
    private String acknowledgedAt;

    /**
     * Süreli onay (2026-11-19, kullanıcı kararı): onayın kendiliğinden düşeceği an (UTC {@code yyyy-MM-ddTHH:mm:ss});
     * null = süresiz (bugünkü davranış). Yalnız onay yazımı ({@code EscalationService.acknowledge}) ve süre bitimi işi
     * ({@code AckExpirySweeper}) yazar; terfi onayı düşürdüğünde bu değer kalır — süre işi yalnız {@code acknowledged = true}
     * satırlara baktığından zararsızdır, terfi geri alınırsa (onay geri gelir) süre de geçerli kalır.
     */
    @Column(name = "ack_expires_at", length = 30)
    private String ackExpiresAt;

    /**
     * Alarmın NEDEN onaylandığı — kullanıcının yazdığı gerekçe.
     *
     * <p>Onay eskiden yalnız "kim" ve "ne zaman" bırakıyordu; haftalar sonra bakan kişi sorunun
     * çözülüp çözülmediğini mi yoksa yalnız susturulduğunu mu bilemiyordu. Manuel onayda zorunlu
     * (en az 3 kelime, sunucuda da doğrulanır); ONAY ÖNCESİ kayıtlarda ve otomatik yollarda null.
     */
    @Column(columnDefinition = "TEXT")
    private String acknowledgedNote;

    @Column(nullable = false)
    private Boolean resolved = false;

    private String resolvedAt;
    private String resolvedBy;

    /** Alarmın NASIL çözüldüğü. Manuel çözümde zorunlu; KENDİLİĞİNDEN kurtarmada null kalır. */
    @Column(columnDefinition = "TEXT")
    private String resolvedNote;

    /**
     * SESSİZ kapanış işareti (O-b2, 2026-09-29): izleme silindi / duraklatıldı / türün bildirimleri kapatıldı / envanter
     * pasifleşti gibi "kurtulmadı, susturuldu" kapanışlarında TRUE. Fırtına çözümü bu üyeleri "kurtarıldı" SAYMAZ (toplu
     * "N monitör kurtarıldı" e-postası/push'u/webhook'u/7-24'ü üretmez). NULL = normal kapanış (eski satırlar dâhil).
     * Metin eşleştirmesi (resolvedBy) yerine açık kolon. Nullable — ddl-auto + idempotent patch güvenli.
     */
    @Column(name = "resolved_silently")
    private Boolean resolvedSilently;

    private String createdAt;
    private String lastReAlertAt;

    /** Kaç kez re-alert gönderildi (ilk alarm hariç) — e-postadaki "Bu Hatırlatma (#N)" için. */
    @Column(name = "realert_count")
    private Integer realertCount = 0;

    /** Alarm fırtınası (storm) bağı — bu incident bir toplu storm'un parçasıysa storm id'si; değilse null.
     *  Set edildiğinde bireysel bildirim bastırılır (toplu alarm/recovery storm üzerinden gider). */
    private Long stormId;

    /** Açılış / yükseltme / hatırlatma e-postasını NÖBETÇİ olarak alan adresler (2026-10-12, virgüllü). Çözüm e-postası
     *  yalnız bunlara gider — devirden sonra yeni nöbetçiye, görmediği alarmın "çözüldü"sü gitmez. Yalnız hedefli UPDATE
     *  yazar ({@code AlertEventRepository.setOncallEmails}); varlık kaydı ezmesin diye salt okunur, istemciye gitmez. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "oncall_emails", columnDefinition = "TEXT", insertable = false, updatable = false)
    private String oncallEmails;

    /**
     * Alarm iletimiyle (2026-11-05) açılış / yükselme / hatırlatma / elle gönderim postasını GERÇEKTEN alan adresler — alıcı
     * takım başına: JSON {@code {"<alıcıTakımId>":["a@x","b@y"]}} (en çok 4000 karakter). Çözüm postası yalnız bunlara gider
     * (canlı yeniden hesaplama yok — iletim sonradan kaldırılsa da açılışı alan çözümü öğrenir). Yalnız hedefli UPDATE yazar
     * ({@code AlertEventRepository.setForwardEmails}); varlık kaydı ezmesin diye salt okunur, istemciye gitmez.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "forward_emails", columnDefinition = "TEXT", insertable = false, updatable = false)
    private String forwardEmails;

    /**
     * Çözüm bildiriminin KALICI işareti (2026-10-21, çok pod R1 / MP-07): {@code PENDING} (çözüm kapısıyla AYNI koşullu
     * UPDATE'te yazılır — bildirim gönderilecek), {@code SENDING} (bir yol sahiplendi, an {@link #resolutionNotifyAt}),
     * {@code DONE} (karar verildi / gönderildi), {@code UNKNOWN} (gönderen pod yarıda durdu — çift gönderim olmasın diye
     * yeniden gönderilmez, izi notification_logs'ta), {@code EXPIRED} (24 saatte gönderilemedi). NULL = işaretsiz (eski satır,
     * sessiz kapanış, fırtına üyesi) — süpürücü dokunmaz. Yalnız hedefli UPDATE yazar; varlık kaydı ezmesin diye salt okunur.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "resolution_notify", length = 16, insertable = false, updatable = false)
    private String resolutionNotify;

    /** {@link #resolutionNotify} son geçişinin anı (ISO UTC) — SENDING sahiplenmesinin bayatlığı buradan ölçülür. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "resolution_notify_at", length = 30, insertable = false, updatable = false)
    private String resolutionNotifyAt;

    /**
     * Titreşim freni (İ2 §14, 2026-12-03): bu açılışta frenin kararı — {@code NOTICE} (eşiği aşan açılış: normal alıcılara
     * "titreşiyor" notuyla TEK bildirim) ya da {@code SUPPRESSED} (pencere içindeki sonraki açılış: tek tek bildirilmez, saatlik
     * özete girer). NULL = fren uygulanmadı (ayar kapalı ya da eşik altı). Yalnız hedefli UPDATE yazar
     * ({@code AlertEventRepository.setFlapBrake}); varlık kaydı ezmesin diye salt okunur. Alarm penceresi rozeti bunu okur.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Column(name = "flap_brake", length = 16, insertable = false, updatable = false)
    private String flapBrake;

    /**
     * Titreşim freninin kapanış bekletmesi (İ2 §14): frenlenen alarmın ilk "kapanabilir" anı (ISO UTC). Kapanış bu andan
     * {@code stable-minutes} dakika sonra yapılır; arada DOWN görülürse sıfırlanır. Yalnız hedefli koşullu UPDATE yazar.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "flap_healthy_since", length = 30, insertable = false, updatable = false)
    private String flapHealthySince;

    /** Monitörün grubu (group_name) — per-group storm scoping için oluşturulurken damgalanır (yalnız
     *  per-group modu açıkken StormService tarafından çözülür); cert-envanteri/grupsuz izlemede null. */
    @Column(name = "group_name")
    private String groupName;

    // ── Transient enrichment (populated by AdminController, not persisted) ──
    @Transient private String  syTeamName;
    @Transient private String  ugTeamName;
    /** Alarmın DAMGALI takımının adı ({@code teamId} → {@code teams.name}; liste ucunda toplu çözülür, 2026-10-01: Alarm
     *  Geçmişi'nin Takım sütunu — istemci takım listesi kapsamlı kullanıcıda / 7/24 operatöründe eksik olabilir). */
    @Transient private String  teamName;
    /** Takım rozeti (tıklanabilir) için kimlik — adla değil id ile modal açılsın. */
    @Transient private Long    syTeamId;
    @Transient private Long    ugTeamId;
    /** Alarmın SAHİP takımları (2026-10-12, {@code AlertOwnership.ownerTeamIds}): bağımsız alarmda yalnız damga, envanter gibi
     *  yönlenen alarmda damga + SY + UG. Nöbetçi gösterimi buna bakar — envanter SY/UG'si bağımsız alarmın sahibi değildir. */
    @Transient private java.util.List<Long> ownerTeamIds;
    @Transient private Integer certTier;
    /** Sertifika alarmının kaynağı (2026-10-08, Alarm Geçmişi izleme tipi rozeti): yalnız dosyadan yüklenen (MANUAL)
     *  kayıtta dolu — arayüz "Manuel sertifika" der. Ağ kaydında ve diğer alarm türlerinde YAZILMAZ (null). */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Transient private String  certSource;
    @Transient private Long    emailSentCount;
    @Transient private Long    emailFailedCount;
    /** Kontak webhook'u (Teams/Slack) ile teslim edilen bildirim sayısı — O-A3-6: webhook-tek teslimat "kimseye ulaşmadı" değildir. */
    @Transient private Long    webhookSentCount;
    /**
     * Aynı domain + alarm tipi için son 30 gündeki TOPLAM alarm sayısı (bu alarm dahil).
     *
     * <p>Tekrar eden sorunu tekil olandan ayırır: "bu ay 4. kez" rozeti, aynı sertifikanın ya da
     * aynı DNS kaydının sürekli alarm ürettiğini tek bakışta gösterir — düz listede bu ancak
     * geçmişi tarayarak fark edilirdi.
     */
    @Transient private Long    repeatCount;
    /** Sertifikanın GÜNCEL son geçerlilik anı (LatestCheck) — alarm anındakinden farklıysa yenilenmiştir. */
    /**
     * Aynı imzanın (alan adı + alarm tipi) geçmişi — 2026-09-16 kullanıcı isteği: "bu alarm en son ne
     * zaman oluştu, ne zamandır sessiz, geçmişte kaç kez açıldı?". Liste ucunda TEK toplu sorguyla
     * doldurulur (kart başına sorgu N+1 olurdu), kalıcı DEĞİL.
     */
    @Transient private Long    historyCount;        // aynı imzayla toplam alarm (tüm zamanlar)
    @Transient private String  historyFirstAt;      // ilk oluşum
    @Transient private String  historyPrevAt;       // BU alarmdan önceki oluşum (yoksa null = ilk kez)
    @Transient private String  historyLastAt;       // imzanın en son oluşumu (bu alarm da olabilir)
    @Transient private String  historyLastResolvedAt; // imzanın en son kapanışı — "ne zamandır sessiz"

    @Transient private String  currentNotAfter;

    /**
     * 7/24 arama kaydı özeti (2026-09-27) — uyarı listesi ve tekil uyarı ucunda TEK toplu sorguyla doldurulur
     * ({@code NocCallLogService.decorate}; kart başına sorgu N+1 olurdu), kalıcı DEĞİL. JSON: {@code noc_call_count},
     * {@code noc_last_call} = {@code {contacted_name, outcome, contacted_at}} (anahtarlar zaten snake_case).
     */
    @Transient private Long    nocCallCount;
    @Transient private java.util.Map<String, Object> nocLastCall;

    /**
     * 7/24'e iletildi mi (2026-10-04) — alarmın 7/24 AÇILIŞ teslimi ({@code noc_deliveries}, anahtar {@code alert:<id>:OPEN})
     * gitmiş sayılan durumdaysa (SENT / SENT_VIA_STORM / QUEUED_RETRY…) iletim anı; aksi halde null. Sayfa başına TEK
     * sorguyla doldurulur ({@code NocAlertFacts.decorate}), kalıcı DEĞİL. JSON: {@code noc_sent_at}, {@code noc_via_storm}.
     */
    @Transient private String  nocSentAt;
    @Transient private Boolean nocViaStorm;

    /**
     * Sahiplen / Çöz / Tekrar bildir bu satırda sunucunun takım kapısından GEÇER mi (2026-10-09) — alarmın SAHİBİ
     * takımlarından biri çağıranın kapsamında ({@code AlertOwnership}: bağımsız izleme alarmında yalnız damgalı takım).
     * Alarm Geçmişi listesi / tekil uç yalnız global olmayan görüntüleyicide doldurur; global görüntüleyicide null (alan
     * yok = kısıt yok). Kalıcı DEĞİL. JSON: {@code act_scope}.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Transient private Boolean actScope;

    /**
     * Yeniden bildir / alıcı önizlemesi kapsamı (2026-10-12, takım erişim paylaşımı): YALNIZ eylem kapsamı paylaşımla
     * gelen satırda {@code false} — arayüz "Tekrar bildir"i gizler (sunucu da reddeder). Diğer satırlarda alan yok
     * ({@code act_scope} kuralı geçerli). Kalıcı DEĞİL. JSON: {@code notify_scope}.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Transient private Boolean notifyScope;

    /**
     * Eylem kapalıysa nedeni sunucu biliyorsa (2026-10-12): {@code "shared_view"} = alarm takım erişim paylaşımıyla YALNIZ
     * görüntülenebiliyor (paylaşımda Çalıştırma düzeyi yok). Diğer satırlarda alan yok. Kalıcı DEĞİL. JSON: {@code act_block}.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Transient private String actBlock;

    /**
     * Alarmı üreten İZLEME (2026-11-19, kullanıcı isteği: alarm satırında izleme adı + "İzlemeyi aç"): {@code {name, type,
     * tab, monitor_id?}} — Alarm Geçmişi liste ucunda toplu çözülür ({@code MonitorRefResolver.pick}, takım duyarlı). Yalnız
     * izleme satırına çözülen olayda yazılır (sertifika / Erişilebilirlik ve çözülemeyen olayda yok). {@code monitor_id}
     * yalnız izleyici o izlemenin takımını okuyabiliyorsa (yoksa bağlantı çıkmaz sokak olurdu). Kalıcı DEĞİL.
     * JSON: {@code monitor_ref}.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @Transient private java.util.Map<String, Object> monitorRef;

    /**
     * Alarm ACILIRKEN damgalanan Bildirim Grubu ({@code teamId} emsali).
     *
     * <p>Neden damga, neden canli cozum degil: alarm surerken monitorun grubu degisirse
     * ilk bildirim bir gruba, cozum bildirimi baska bir gruba giderdi — alarmi acan ekip
     * kapandigini HIC ogrenemezdi. Damga uc bildirim yolunun (ilk / cozum / yeniden
     * gonderim) ayni aliciya gitmesini garantiler.
     *
     * <p>Damgali grup silinmis/pasifse cozumleme zincirin kalanina duser.
     */
    @jakarta.persistence.Column(name = "notification_group_id")
    private Long notificationGroupId;
}
