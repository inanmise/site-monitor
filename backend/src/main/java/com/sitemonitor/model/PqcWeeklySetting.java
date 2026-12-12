package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Kuantum geçişi haftalık takım özeti ayarı (2026-12-12, paket G1): takım başına TEK satır. Varsayılan KAPALI — satır
 * yoksa ya da {@code enabled} false ise o takıma hiçbir özet gitmez. Gün (1 = Pazartesi … 7 = Pazar) ve saat
 * ("HH:mm", Europe/Istanbul) takımın kendi seçimi; kanallar (e-posta / push) ayrı ayrı açılır. {@code since} = açma /
 * gün / saat en son değiştiğinde: "zamanı kaçırıldı" izi yalnız bu andan sonraki dilimler için yazılır.
 *
 * <p>Yazımlar JDBC ile ({@code PqcWeeklySummaryService}, yalnız değişen sütun); entity yalnız tabloyu {@code ddl-auto} ile
 * kurar. Takım silinince yetim kural siler. Kişisel veri: yalnız son değiştirenin görünen adı.
 */
@Entity
@Table(name = "pqc_weekly_settings")
@Getter @Setter @NoArgsConstructor
public class PqcWeeklySetting {

    @Id
    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "mail_on")
    private Boolean mail;

    @Column(name = "push_on")
    private Boolean push;

    /** 1 = Pazartesi … 7 = Pazar. */
    @Column(name = "send_day")
    private Integer day;

    /** "HH:mm" (Europe/Istanbul). */
    @Column(name = "send_time", length = 5)
    private String sendTime;

    @Column(name = "since", length = 30)
    private String since;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "updated_by", length = 200)
    private String updatedBy;
}
