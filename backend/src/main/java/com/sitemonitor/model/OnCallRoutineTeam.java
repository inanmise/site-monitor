package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

/**
 * Nöbet rutini — takım başına TEK satır: kontrol listesi şablonu (JSON) + takım ayarları (JSON) (2026-11-26). Satır yalnız
 * hedefli koşullu SQL ile yazılır ({@code OnCallRoutineStore}); okunan nesne ASLA {@code save} edilmez. {@code enabled} =
 * ayardaki "etkin" VE en az bir etkin görev — işin ucuz kapısı.
 */
@Entity
@DynamicUpdate
@Table(name = "oncall_routine_teams",
        uniqueConstraints = @UniqueConstraint(name = "uk_ort_team", columnNames = "team_id"))
@Data
@NoArgsConstructor
public class OnCallRoutineTeam {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "template_json", columnDefinition = "TEXT")
    private String templateJson;

    @Column(name = "template_version", nullable = false)
    private Integer templateVersion = 0;

    @Column(name = "tasks_active", nullable = false)
    private Integer tasksActive = 0;

    @Column(name = "template_updated_at", length = 30)
    private String templateUpdatedAt;

    @JsonIgnore
    @Column(name = "template_updated_by_id")
    private Long templateUpdatedById;

    @Column(name = "template_updated_by_name", length = 200)
    private String templateUpdatedByName;

    @Column(name = "settings_json", columnDefinition = "TEXT")
    private String settingsJson;

    @Column(name = "settings_version", nullable = false)
    private Integer settingsVersion = 0;

    @Column(name = "settings_updated_at", length = 30)
    private String settingsUpdatedAt;

    @Column(name = "settings_updated_by_name", length = 200)
    private String settingsUpdatedByName;

    @Column(nullable = false)
    private Boolean enabled = false;

    @Column(name = "enabled_since", length = 10)
    private String enabledSince;

    @Column(name = "paused_since", length = 10)
    private String pausedSince;

    /**
     * Kapatılmış son ISO hafta (Pazartesi {@code yyyy-MM-dd}) / ay ({@code yyyy-MM}) — dönem kapanışı en eskiden yeniye
     * koşar, bu işaretin altındaki dönem bir daha kapatılmaz (yeniden başlatma / başka pod kapanıştan sonra PENDING'e çekilen
     * görevi yeniden MISSED yapmasın). Yalnız koşullu, tekdüze (artan) UPDATE yazar.
     */
    @Column(name = "week_closed_through", length = 10)
    private String weekClosedThrough;

    @Column(name = "month_closed_through", length = 7)
    private String monthClosedThrough;

    @Column(name = "created_at", length = 30, nullable = false)
    private String createdAt;

    /**
     * Yumuşak silme (2026-12-02): dolu = takımın rutini SİLİNDİ (şablon + ayarlar durur; gün kayıtları, işaretler, sorunlar,
     * devirler korunur). Yalnız hedefli koşullu UPDATE yazar ({@code OnCallRoutineStore.markDeleted / markRestored /
     * startFresh}). NULL (eski satır dahil) = silinmemiş. Silerken {@code enabled = FALSE} de yazılır — sütunu bilmeyen eski
     * sürüm pod rutini "kapalı" görür.
     */
    @Column(name = "deleted_at", length = 30)
    private String deletedAt;

    @JsonIgnore
    @Column(name = "deleted_by_id")
    private Long deletedById;

    @Column(name = "deleted_by_name", length = 200)
    private String deletedByName;

    /** Son geri getirme / sıfırdan başlama anı (UTC) — bu andan önceki olayların bildirimi bir daha gönderilmez. */
    @Column(name = "restored_at", length = 30)
    private String restoredAt;

    @Column(name = "restored_by_name", length = 200)
    private String restoredByName;

    /**
     * Kapanmış silinme aralıkları (JSON {@code [{"from":"yyyy-MM-dd","to":"yyyy-MM-dd"}]}, İstanbul günü, uçlar dahil, en
     * çok 100 — en eski düşer). Bu günler kapanışta MISSED / INCOMPLETE yapılmaz, istatistikte beklenen sayılmaz.
     */
    @Column(name = "deleted_ranges", columnDefinition = "TEXT")
    private String deletedRanges;

    /**
     * Gün kapanışının kalıcı işareti (2026-12-11): bu güne kadar (dahil) her gün KARAR verilmiş (kapatıldı, kapatılacak bir
     * şey yoktu, iş günü değildi, duraklatılmış / silinmiş günü). İş kesintisi 8 günü aşsa da işaretten sonraki günler geç
     * de olsa kapanır. NULL = eski satır (son 8 gün taranır). Yalnız koşullu, tekdüze (artan) UPDATE yazar.
     */
    @Column(name = "day_closed_through", length = 10)
    private String dayClosedThrough;

    /**
     * Kapanışı borç kalan günler (2026-12-11; JSON {@code [{"from":"yyyy-MM-dd","to":"yyyy-MM-dd"}]}, İstanbul günü, uçlar
     * dahil, en çok 40): duraklatılan rutin, iş o günleri kapatmadan yeniden etkinleştirilince {@code enabled_since} bugüne geçer — gün
     * sonu rutini ETKİN bulmuş bu günler burada kalır ve normal kuralla kapanır. Yalnız hedefli koşullu UPDATE yazar.
     */
    @Column(name = "day_close_owed", length = 2000)
    private String dayCloseOwed;

    /**
     * Kapanışı borç kalan hafta / ay dönemleri (inceleme 2026-12-11 #5; JSON {@code [{"from","to"}]}, İstanbul günü, uçlar
     * dahil, en çok 40): rutin duraklatılınca / silinince gün sonu ETKİN bulunmuş son güne kadarki aralık — son günü bu aralığa
     * düşen dönem rutin sonradan duraklatılsa / silinse / yeniden etkinleştirilse de kapanır. İş, aralıktaki son dönemi
     * kapatınca aralığı siler. Yalnız hedefli koşullu UPDATE yazar.
     */
    @Column(name = "period_close_owed", length = 2000)
    private String periodCloseOwed;
}
